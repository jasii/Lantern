"""The library, a card and its audio.

A card whose tracks were rearranged or refreshed and that has more than one audio file gives each track the address
/api/audio/{slug}/{num}/{version} (version = TracksChangedAt in milliseconds), because players cache audio by address. It answers
like /api/audio/{slug}/{num}, which keeps working; a version that is not the current one is 404 "This card has changed"."""
from __future__ import annotations

import re
import time
import urllib.parse
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request

from .archives import (
    build_library,
    build_range_response,
    ensure_audio_extracted,
    get_card_by_slug,
    audio_version,
)
from . import abs_card_files, abs_cards, loudness
from .card_overrides import apply_track_titles
from .auth import get_client_ip, require_unlocked, require_user
from .chapters import chapter_marks, chapterize, progress_out, wants_chapters
from .clients import identify_client
from .collection_store import cover_urls, final_by_slug, thumb_urls
from .compressed_json import compressed_json
from .config import ARCHIVES_DIR, CACHE_DIR
from .db import downloads_allowed, get_db, log_activity
from .parental import CardFilter, age_shelves, check_card, ensure_listenable, wants_all

router = APIRouter(tags=["library"])


def normalize_languages(raw: str | None) -> list[str]:
    if not raw:
        return []
    cleaned = re.sub(r"[\[\]'\"]", "", str(raw))
    tokens = [t.strip().lower() for t in re.split(r"[\s,;/]+", cleaned) if t.strip()]
    out: list[str] = []
    for t in tokens:
        if t in ("en", "english") or t.startswith(("en-", "en_")):
            code = "en"
        elif t in ("es", "spanish", "español", "espanol") or t.startswith(("es-", "es_")):
            code = "es"
        else:
            code = t.split("-")[0].split("_")[0]
        if code and code not in out:
            out.append(code)
    return out


# Only the server reads these, and they made up most of the library list. The card page asks
# /api/cards/{slug}/files for the manifest and raw files.
CARD_UNLISTED = frozenset({"raw", "manifest", "cacheRoot"})
TRACK_UNLISTED = frozenset({"audioMember", "audioFileName", "sha256", "bytes"})


def listed(card: dict[str, Any]) -> dict[str, Any]:
    """A copy of the card as the library list sends it (the card itself is cached and stays whole)."""
    out = {k: v for k, v in card.items() if k not in CARD_UNLISTED}
    if "tracks" in out:
        out["tracks"] = [{k: v for k, v in t.items() if k not in TRACK_UNLISTED} for t in out["tracks"]]
    return out


@router.get("/api/library")
def get_library(
    request: Request,
    q: str | None = Query(default=None),
    category: str | None = Query(default=None),
    language: str | None = Query(default=None),
    sort: str = Query(default="title"),
    all_cards: int = Query(default=0, alias="all"),
    user: dict[str, Any] = Depends(require_user),
):
    # `all=1` lists the whole library, only for a child's session a parent has just unlocked.
    flt = CardFilter(user, all_access=bool(all_cards) and bool(user.get("parent_unlocked")))
    chapters = wants_chapters(request)
    cards = flt.apply(build_library())
    with get_db() as db:
        collections = final_by_slug(db, cards)
        # Only the collections this person sees: the names and pictures of the others belong to other families.
        visible_names = {name for names in collections.values() for name in names}
        collection_covers = cover_urls(db, visible_names)
        collection_thumb_covers = thumb_urls(db, visible_names)
        prog_rows = db.execute(
            "SELECT card_slug, track_num, position_sec, total_sec, is_finished, updated_at FROM playback_progress WHERE user_id = ?",
            (user["id"],),
        ).fetchall()
        stat_rows = db.execute(
            "SELECT card_slug, play_count, total_listen_sec, last_played_at FROM listening_stats WHERE user_id = ?",
            (user["id"],),
        ).fetchall()
        up_next_rows = db.execute(
            "SELECT card_slug, added_at FROM up_next WHERE user_id = ?",
            (user["id"],),
        ).fetchall()
        can_download = downloads_allowed(db)
        # One answer for every card, so the list stays as quick as it was.
        gain_map = loudness.gains(db, cards)
    progress_map = {r["card_slug"]: dict(r) for r in prog_rows}
    stats_map = {r["card_slug"]: dict(r) for r in stat_rows}
    up_next_map = {r["card_slug"]: r["added_at"] for r in up_next_rows}

    q_norm = (q or "").strip().lower()
    cat_norm = (category or "").strip().lower()
    lang_norm = (language or "").strip().lower()

    out = []
    for c in cards:
        meta = c.get("card") or {}
        if cat_norm and cat_norm != "all":
            if (meta.get("Category") or "").strip().lower() != cat_norm:
                continue
        if lang_norm and lang_norm != "all":
            langs = normalize_languages(meta.get("Languages"))
            req_langs = normalize_languages(lang_norm)
            if not any(rl in langs for rl in req_langs):
                continue
        if q_norm:
            haystack = " ".join(
                [
                    meta.get("Title", ""),
                    meta.get("Author", ""),
                    meta.get("Description", ""),
                    meta.get("CardID", ""),
                    c.get("archiveName", ""),
                    " ".join(t.get("title", "") for t in c.get("tracks", [])),
                    " ".join((c.get("trackTitles") or {}).values()),
                ]
            ).lower()
            if q_norm not in haystack:
                continue

        item = dict(c)
        if not can_download:
            item["downloadUrl"] = ""  # the clients hide their download buttons
        item["collections"] = collections.get(c["slug"], [])
        item["progress"] = progress_map.get(c["slug"])
        if chapters:
            item["progress"] = progress_out(c, item["progress"])
        item["stats"] = stats_map.get(c["slug"]) or {"play_count": 0, "total_listen_sec": 0.0, "last_played_at": 0.0}
        if flt.curated:
            item["onShelf"] = c["slug"] in flt.shelf
        item["gainDb"] = gain_map.get(c["slug"])
        item["inUpNext"] = c["slug"] in up_next_map
        item["upNextAddedAt"] = up_next_map.get(c["slug"], 0.0)
        archive = ARCHIVES_DIR / c.get("archiveName", "")
        # ctime is when the file landed here; a copy can keep an old mtime.
        item["addedAt"] = archive.stat().st_ctime if archive.is_file() else float(c.get("addedAt") or 0.0)
        item["totalDuration"] = sum(float(t.get("duration") or 0) for t in c.get("tracks", []))
        if chapters:
            item = {**chapterize(c), **{k: v for k, v in item.items() if k != "tracks"}} if chapter_marks(c) else item
        item = apply_track_titles(item)
        out.append(item)

    if flt.mode == "curated":
        pass  # a curated child sees the books in shelf order
    elif sort == "recent":
        out.sort(key=lambda x: (x["progress"]["updated_at"] if x.get("progress") else 0.0), reverse=True)
    elif sort == "most_played":
        out.sort(key=lambda x: (x["stats"]["total_listen_sec"], x["stats"]["play_count"]), reverse=True)
    elif sort == "duration":
        out.sort(key=lambda x: x["totalDuration"], reverse=True)
    else:
        out.sort(key=lambda x: (x.get("card", {}).get("Title") or "").lower())

    with get_db() as db:
        shelves = age_shelves(db, user, out)
    # Collections with a picture chosen by hand: name -> URL (the others show their first card's cover).
    return compressed_json(
        request,
        {
            "cards": [listed(c) for c in out],
            "collectionCovers": collection_covers,
            "collectionThumbCovers": collection_thumb_covers,
            "ageShelves": shelves,
        },
    )


@router.get("/api/library/has/{card_id}")
def has_card(card_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    """Report whether a card with this CardID (case-sensitive) is in the library."""
    wanted = card_id.strip()
    for c in CardFilter(user, wants_all(user, request)).apply(build_library()):
        if (c.get("card", {}).get("CardID") or "").strip() == wanted:
            return {
                "cardId": wanted,
                "exists": True,
                "slug": c["slug"],
                "title": c.get("card", {}).get("Title"),
                "archiveName": c.get("archiveName"),
            }
    return {"cardId": wanted, "exists": False}


@router.get("/api/cards/{slug}")
def get_card(slug: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    card = check_card(user, get_card_by_slug(slug), "Card not found", wants_all(user, request))
    with get_db() as db:
        gain = loudness.gains(db, [card])[card["slug"]]
    return {"card": {**apply_track_titles(chapterize(card) if wants_chapters(request) else card), "gainDb": gain}}


@router.get("/api/cards/{slug}/files")
def get_card_files(slug: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    """The manifest and raw files for the card page. An Audiobookshelf card has no archive, so its files are built here;
    they are not part of the card itself, which goes to every client in the library list."""
    card = check_card(user, get_card_by_slug(slug), "Card not found", wants_all(user, request))
    built = abs_card_files.build(card) if card.get("source") == abs_cards.SOURCE_NAME else None
    return built or {"manifest": card.get("manifest") or {}, "raw": card.get("raw") or {}, "hashing": False}


@router.post("/api/library/{slug}/clear-progress")
def clear_progress(slug: str, user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        db.execute(
            "DELETE FROM playback_progress WHERE user_id = ? AND card_slug = ?",
            (user["id"], slug),
        )
    return {"ok": True}


@router.post("/api/library/{slug}/mark-finished")
def mark_finished(slug: str, user: dict[str, Any] = Depends(require_user)):
    card = check_card(user, get_card_by_slug(slug))
    tracks = card.get("tracks") or []
    last_track = tracks[-1] if tracks else {"num": 1, "duration": 0.0}
    track_num = int(last_track.get("num") or 1)
    dur = float(last_track.get("duration") or 0.0)
    position = dur
    if card.get("customOrder") and (marks := chapter_marks(card)):
        position = max(marks[-1]["start"], marks[-1]["end"] - 0.05)  # the end of the last chapter shown
    now = time.time()
    with get_db() as db:
        db.execute(
            """
            INSERT OR REPLACE INTO playback_progress
            (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at)
            VALUES (?, ?, ?, ?, ?, 1, ?)
            """,
            (user["id"], slug, track_num, position, dur, now),
        )
    return {"ok": True}


@router.post("/api/library/{slug}/up-next")
def add_up_next(slug: str, user: dict[str, Any] = Depends(require_user)):
    check_card(user, get_card_by_slug(slug))
    with get_db() as db:
        db.execute(
            "INSERT OR REPLACE INTO up_next (user_id, card_slug, added_at) VALUES (?, ?, ?)",
            (user["id"], slug, time.time()),
        )
    return {"ok": True, "inUpNext": True}


@router.delete("/api/library/{slug}/up-next")
def remove_up_next(slug: str, user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        db.execute(
            "DELETE FROM up_next WHERE user_id = ? AND card_slug = ?",
            (user["id"], slug),
        )
    return {"ok": True, "inUpNext": False}


@router.get("/api/audio/{slug}/{track_num}")
def stream_audio(slug: str, track_num: int, request: Request, user: dict[str, Any] = Depends(require_user)):
    ensure_listenable(user, slug, wants_all(user, request))
    # Books from Audiobookshelf are proxied; everything else comes out of its archive.
    proxied = abs_cards.proxy_track(slug, track_num, request.headers.get("range"))
    if proxied:
        card, track, response = proxied
        audio_file = None
    else:
        result = ensure_audio_extracted(slug, track_num)
        if not result:
            raise HTTPException(status_code=404, detail="Audio track not found")
        card, track, audio_file = result
        response = None

    # Log initial stream start (Range starting at 0 or no Range header)
    range_hdr = request.headers.get("range", "")
    if not range_hdr or range_hdr.startswith("bytes=0-"):
        log_activity(
            "stream_start",
            user_id=user["id"],
            username=user["username"],
            card_slug=slug,
            card_title=card["card"].get("Title"),
            track_num=track_num,
            client_name=identify_client(request)[0],
            ip_address=get_client_ip(request),
            details={"trackTitle": track["title"]},
        )

    return response if response is not None else build_range_response(request, audio_file)


@router.get("/api/audio/{slug}/{track_num}/{version}")
def stream_audio_version(
    slug: str, track_num: int, version: int, request: Request, user: dict[str, Any] = Depends(require_user)
):
    """The same audio under an address that changes with the card's tracks, so no player takes an old copy for it."""
    ensure_listenable(user, slug, wants_all(user, request))
    card = get_card_by_slug(slug)
    if not card or version != audio_version((card.get("card") or {}).get("TracksChangedAt")):
        raise HTTPException(status_code=404, detail="This card has changed")
    return stream_audio(slug, track_num, request, user)


def check_downloads_on() -> None:
    with get_db() as db:
        if not downloads_allowed(db):
            raise HTTPException(status_code=403, detail="Downloads are turned off")


def check_card_download(user: dict[str, Any], card: dict[str, Any] | None, not_found: str) -> None:
    """403 or 404 when this user may not download the card (None: a file no card was read from)."""
    flt = CardFilter(user)
    if flt.active and (card is None or not flt.allows(card)):
        why = flt.refusal(card) if card else None
        raise HTTPException(status_code=403 if why else 404, detail=why or not_found)


@router.get("/archives/{filename:path}")
def download_archive(filename: str, request: Request, user: dict[str, Any] = Depends(require_unlocked)):
    check_downloads_on()
    decoded = urllib.parse.unquote(filename)
    target = (ARCHIVES_DIR / decoded).resolve()
    if not target.is_relative_to(ARCHIVES_DIR.resolve()) or not target.is_file():
        raise HTTPException(status_code=404, detail="Archive not found")

    card = next((c for c in build_library() if c["archiveName"] == target.name), None)
    check_card_download(user, card, "Archive not found")
    log_activity(
        "download_7z",
        user_id=user["id"],
        username=user["username"],
        card_slug=card["slug"] if card else None,
        card_title=card["card"].get("Title") if card else target.name,
        client_name=identify_client(request)[0],
        ip_address=get_client_ip(request),
        details={"filename": target.name, "bytes": target.stat().st_size},
    )
    return build_range_response(request, target, download_name=target.name)


# Anyone can fetch from the cache, and its files come out of uploaded archives, so only pictures
# are served, and the sandbox stops a script inside an SVG from running as this site.
IMAGE_SUFFIXES = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg"}
IMAGE_HEADERS = {
    "Content-Security-Policy": "sandbox; default-src 'none'; style-src 'unsafe-inline'",
    "X-Content-Type-Options": "nosniff",
}


def cache_image(rel_path: str) -> Path | None:
    root = CACHE_DIR.resolve()
    target = (CACHE_DIR / urllib.parse.unquote(rel_path)).resolve()
    if not target.is_relative_to(root) or target.suffix.lower() not in IMAGE_SUFFIXES or not target.is_file():
        return None
    return target


@router.get("/cache/{rel_path:path}")
def serve_cache_file(rel_path: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    target = cache_image(rel_path)
    if not target:
        raise HTTPException(status_code=404, detail="Cached file not found")
    # Each card's files sit in a folder named after its slug; another household's cards look missing.
    slug = target.resolve().relative_to(CACHE_DIR.resolve()).parts[0]
    if not CardFilter(user).is_shared(slug):
        raise HTTPException(status_code=404, detail="Cached file not found")
    response = build_range_response(request, target)
    response.headers.update(IMAGE_HEADERS)
    # Covers and icons only change when the archive does: let browsers keep them a day.
    # private: the file is only served after sign-in, so a shared cache must not hand it to anyone else.
    response.headers["Cache-Control"] = "private, max-age=86400"
    return response
