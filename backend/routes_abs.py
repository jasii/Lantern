from __future__ import annotations

import base64
import datetime as dt
import json
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from fastapi.responses import PlainTextResponse
from pydantic import BaseModel, Field

from .archives import (
    build_library,
    build_range_response,
    ensure_audio_extracted,
    get_card_by_slug,
)
from . import abs_cards, card_overrides, collection_store
from .auth import (
    abs_claims,
    app_password_fingerprint,
    create_access_token,
    create_refresh_token,
    decode_access_token,
    decode_refresh_token,
    extract_token_from_request,
    get_client_ip,
    is_signed_out,
    require_admin,
    require_user,
    session_key,
    _with_household,
    sign_out,
)
from .routes_library import IMAGE_HEADERS, cache_image
from .config import ASSETS_DIR
from .db import check_password, get_db, log_activity
from .home_devices import extend_ties
from .households import is_child_account, legacy_role, memberships, resolve_active
from .limits import MAX_SESSION_LISTEN, number, seconds, text
from .parental import CardFilter, card_allowed, check_card, ensure_listenable, enforce_rest
from .plays import record_listen
from .ratelimit import AddressFailures, LoginAttempt
from .sign_in import ABS_FAMILY_REQUIRED, closest, find_candidates, matching
from .routes_collections import UpdateCollection, create_collection_row, delete_collection, update_collection

router = APIRouter(tags=["audiobookshelf-compat"])

LIBRARY_ID = "lantern-main"
# AudioBooth warns about anything older than 2.22.0.
ABS_VERSION = "2.26.0"
SESSION_TTL_SECONDS = 48 * 3600


class AbsLoginRequest(BaseModel):
    username: str = Field(max_length=200)
    password: str = Field(max_length=1024)


def _abs_server_settings() -> dict[str, Any]:
    return {
        "id": "lantern-abs-server",
        "scannerFindCovers": False,
        "scannerCoverProvider": "audible",
        "scannerParseSubtitle": False,
        "scannerPreferMatchedMetadata": False,
        "storeCoverWithItem": False,
        "storeMetadataWithItem": False,
        "sortingIgnorePrefix": False,
        "sortingPrefixes": ["the", "a"],
        "chromecastEnabled": False,
        "dateFormat": "MM/dd/yyyy",
        "timeFormat": "h:mm a",
        "language": "en-us",
        "version": ABS_VERSION,
    }


def _refresh_for(user: dict[str, Any], token: str) -> str:
    claims = decode_access_token(token)
    # A device token gets itself back: minting a sign-in from it would outlive deleting it.
    if not claims:
        return token
    return create_refresh_token(
        user["id"], user["username"], user["role"], session_key(token, claims), household_id=claims.get("household_id"), **abs_claims(claims)
    )


def _abs_user_payload(user: dict[str, Any], token: str, refresh_token: str | None = None) -> dict[str, Any]:
    with get_db() as db:
        prog_rows = db.execute(
            "SELECT * FROM playback_progress WHERE user_id = ?",
            (user["id"],),
        ).fetchall()

        bookmark_rows = db.execute(
            "SELECT * FROM abs_bookmarks WHERE user_id = ? ORDER BY card_slug, time",
            (user["id"],),
        ).fetchall()
        hidden_series = _hidden_series(db, user)

    flt = CardFilter(user)
    if flt.active:
        # A story lock or shelf hides the child's progress on other books too.
        visible = {c["slug"] for c in flt.apply(build_library())}
        prog_rows = [p for p in prog_rows if p["card_slug"] in visible]
        bookmark_rows = [b for b in bookmark_rows if b["card_slug"] in visible]
    media_progress = [_progress_json(user, p) for p in prog_rows]

    return {
        "id": user["id"],
        "username": user["username"],
        "type": "admin" if user["role"] == "admin" else "user",
        "token": token,
        # ABS 2.26+ clients expect JWT access/refresh tokens next to the legacy token.
        "accessToken": token,
        "refreshToken": refresh_token or _refresh_for(user, token),
        "mediaProgress": media_progress,
        "seriesHideFromContinueListening": hidden_series,
        "bookmarks": [_bookmark_json(b) for b in bookmark_rows],
        "isActive": True,
        "isLocked": False,
        "lastSeen": int(time.time() * 1000),
        "createdAt": int(time.time() * 1000),
        "permissions": {
            "download": user["role"] != "kid",
            "update": user["role"] == "admin",
            "delete": user["role"] == "admin",
            "upload": user["role"] == "admin",
            "accessAllLibraries": True,
            "accessAllTags": True,
            "accessExplicitContent": True,
        },
        "librariesAccessible": [],
        "itemTagsAccessible": [],
    }


def _progress_json(user: dict[str, Any], p: Any) -> dict[str, Any]:
    dur = p["total_sec"] or 0
    pos = p["position_sec"] or 0
    updated = int((p["updated_at"] or 0) * 1000)
    return {
        "id": f"mp-{user['id']}-{p['card_slug']}",
        "userId": user["id"],
        "libraryItemId": p["card_slug"],
        "episodeId": None,
        "mediaItemId": f"med-{p['card_slug']}",
        "mediaItemType": "book",
        "duration": dur,
        "progress": min(1.0, pos / dur) if dur > 0 else 0.0,
        "currentTime": pos,
        "isFinished": bool(p["is_finished"]),
        "hideFromContinueListening": bool(p["hide_from_continue"]),
        "ebookLocation": None,
        "ebookProgress": None,
        "lastUpdate": updated,
        "startedAt": updated,
        "finishedAt": updated if p["is_finished"] else None,
    }


def _bookmark_json(b: Any) -> dict[str, Any]:
    t = b["time"]
    return {
        "libraryItemId": b["card_slug"],
        "title": b["title"],
        "time": int(t) if float(t).is_integer() else t,
        "createdAt": int(b["created_at"] * 1000),
    }


def _card_to_abs_item(
    card: dict[str, Any],
    token: str | None = None,
    expanded: bool = False,
    series_names: list[str] | None = None,
) -> dict[str, Any]:
    card = card_overrides.apply_track_titles(card)
    slug = card["slug"]
    meta = card.get("card") or {}
    tracks = card.get("tracks") or []
    title = meta.get("Title") or card["archiveName"]
    author = meta.get("Author") or "Unknown Author"
    description = meta.get("Description") or ""

    total_duration = 0.0
    abs_tracks = []
    abs_chapters = []
    abs_audio_files = []

    tok_q = f"?token={urllib.parse.quote(token)}" if token else ""

    for idx, t in enumerate(tracks):
        dur = float(t.get("duration") or 0.0)
        start_offset = total_duration
        end_offset = start_offset + dur
        total_duration = end_offset

        num = t["num"]
        ino = f"{slug}-{num}"
        content_url = f"/api/abs/stream/{slug}/{num}{tok_q}"

        abs_tracks.append(
            {
                "index": idx + 1,
                "ino": ino,
                "startOffset": start_offset,
                "duration": dur,
                "title": t["title"],
                "contentUrl": content_url,
                "mimeType": t.get("mimeType") or "audio/mp4",
                "codec": "aac",
                "metadata": {
                    "filename": t.get("audioFileName") or f"{num} - {t['title']}.m4a",
                    "ext": ".m4a",
                    "path": t.get("audioMember") or "",
                    "relPath": t.get("audioFileName") or "",
                    "size": t.get("bytes") or 0,
                },
            }
        )

        if not card.get("chapters"):
            abs_chapters.append(
                {
                    "id": idx,
                    "start": start_offset,
                    "end": end_offset,
                    "title": t["title"],
                }
            )

        abs_audio_files.append(
            {
                "index": idx + 1,
                "ino": ino,
                "metadata": {
                    "filename": t.get("audioFileName") or f"{num} - {t['title']}.m4a",
                    "ext": ".m4a",
                    "path": t.get("audioMember") or "",
                    "relPath": t.get("audioFileName") or "",
                    "size": t.get("bytes") or 0,
                },
                "addedAt": int(time.time() * 1000),
                "updatedAt": int(time.time() * 1000),
                "trackNumFromMeta": num,
                "duration": dur,
                "bitRate": 128000,
                "format": "QuickTime / MOV",
                "codec": "aac",
                "channels": 2,
                "mimeType": "audio/mp4",
            }
        )

    # Books from Audiobookshelf keep their real chapters, which can sit inside a single file.
    chapters = card.get("chapters") or []
    if card.get("customOrder"):  # other apps expect time order; the rearranged order is Lantern's own
        chapters = sorted(chapters, key=lambda c: c["start"])
    abs_chapters = abs_chapters or [
        {"id": i, "start": c["start"], "end": c["end"], "title": c["title"]} for i, c in enumerate(chapters)
    ]
    cover_path = f"/api/items/{slug}/cover" if card.get("coverUrl") else None

    item: dict[str, Any] = {
        "id": slug,
        "ino": slug,
        "libraryId": LIBRARY_ID,
        "folderId": "lantern-folder-1",
        # Cards from Audiobookshelf have no archive to point at.
        "path": f"/audiobookshelf/{slug}" if card.get("source") else f"/archives/{card['archiveName']}",
        "relPath": slug if card.get("source") else card["archiveName"],
        "isFile": False,
        "mtimeMs": int(time.time() * 1000),
        "ctimeMs": int(time.time() * 1000),
        "birthtimeMs": int(time.time() * 1000),
        "addedAt": int(time.time() * 1000),
        "updatedAt": int(time.time() * 1000),
        "isMissing": False,
        "isInvalid": False,
        "mediaType": "book",
        "media": {
            "id": f"med-{slug}",
            "libraryItemId": slug,
            "metadata": {
                "title": title,
                "titleIgnorePrefix": title,
                "subtitle": f"Card {meta.get('CardID', '')}".strip(),
                "authors": [{"id": _author_id(author), "name": author}],
                "narrators": [],
                "series": [{"id": _series_id(n), "name": n, "sequence": None} for n in series_names or []],
                "genres": [meta.get("Category", "stories")] if meta.get("Category") else [],
                "publishedYear": None,
                "description": description,
                "language": meta.get("Languages", "en"),
                "explicit": False,
                "authorName": author,
                "authorNameLF": author,
                "narratorName": "",
                "seriesName": ", ".join(series_names or []),
            },
            "coverPath": cover_path,
            "tags": [meta.get("Category", "stories")] if meta.get("Category") else [],
            "audioFiles": abs_audio_files,
            "chapters": abs_chapters,
            "duration": total_duration,
            "size": card.get("archiveSize") or 0,
            "numTracks": len(tracks),
            "numAudioFiles": len(tracks),
            "numChapters": len(abs_chapters),
            "tracks": abs_tracks,
        },
        "numFiles": len(tracks) + 1,
        "size": card.get("archiveSize") or 0,
    }
    if expanded:
        item["libraryFiles"] = []
    return item


@router.get("/status")
def abs_status():
    return {
        "app": "audiobookshelf",
        "serverVersion": ABS_VERSION,
        "isInit": True,
        "language": "en-us",
        "authMethods": ["local"],
    }


@router.post("/login")
def abs_login(body: AbsLoginRequest, request: Request):
    ip = get_client_ip(request)
    # Checked before the password is hashed: an address that keeps failing is turned away early.
    failures = AddressFailures(ip)
    attempt = LoginAttempt(ip, body.username)
    with get_db() as db:
        candidates = find_candidates(db, body.username)
    # A child signs in with the app password a parent set, never with their account password.
    ok = matching(candidates, body.password, app_password_for_children=True)
    if not ok:
        failures.failed()
        log_activity(
            "login_failed",
            user_id=candidates[0].user["id"] if len(candidates) == 1 else None,
            username=body.username.strip(),
            client_name="Audiobookshelf Client",
            ip_address=ip,
        )
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid username or password")
    ok = closest(ok)
    if len(ok) > 1:
        # The same name and password in more than one family. Nothing about which families, or how many.
        attempt.refund()
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail=ABS_FAMILY_REQUIRED)
    picked = ok[0]
    user, household_id, household_role, child = picked.user, picked.household_id, picked.household_role, picked.child

    attempt.succeeded()
    user_dict = dict(user)
    server_admin = bool(user["is_server_admin"]) or user["role"] == "admin"
    user_dict["role"] = legacy_role(server_admin, household_role, user["role"])
    # A child's token is tied to the app password it was made with, so changing the password ends it.
    extra = {"afp": app_password_fingerprint(user["abs_password_hash"])} if child else {}
    token = create_access_token(user_dict["id"], user_dict["username"], user_dict["role"], household_id=household_id, **extra)
    log_activity(
        "login_success",
        user_id=user_dict["id"],
        username=user_dict["username"],
        client_name=request.headers.get("user-agent", "Audiobookshelf Client")[:60],
        ip_address=ip,
    )
    return {
        "user": _abs_user_payload(user_dict, token),
        "userDefaultLibraryId": LIBRARY_ID,
        "ereaderDevices": [],
        "serverSettings": _abs_server_settings(),
        "Source": "local",
    }


@router.post("/auth/refresh")
def abs_refresh(request: Request):
    refresh = request.headers.get("x-refresh-token", "").strip()
    claims = decode_refresh_token(refresh) if refresh else None
    if not claims or is_signed_out(refresh, claims):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid refresh token")
    with get_db() as db:
        row = db.execute(
            "SELECT id, username, role, max_volume, is_active, is_server_admin FROM users WHERE id = ?",
            (claims.get("sub"),),
        ).fetchone()
        user_dict = _with_household(db, dict(row), claims.get("household_id")) if row else {}
    if not row or not row["is_active"]:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid refresh token")
    sid = session_key(refresh, claims)
    access = create_access_token(user_dict["id"], user_dict["username"], user_dict["role"], sid, claims.get("household_id"), **abs_claims(claims))
    fresh = create_refresh_token(user_dict["id"], user_dict["username"], user_dict["role"], sid, claims.get("household_id"), **abs_claims(claims))
    extend_ties(sid)
    return {
        "user": _abs_user_payload(user_dict, access, fresh),
        "userDefaultLibraryId": LIBRARY_ID,
        "serverSettings": _abs_server_settings(),
    }


@router.post("/logout")
def abs_logout(request: Request):
    for token in (extract_token_from_request(request), request.headers.get("x-refresh-token")):
        if token:
            sign_out(token)
    return {"success": True}


@router.post("/api/authorize")
def abs_authorize(request: Request, user: dict[str, Any] = Depends(require_user)):
    token = extract_token_from_request(request) or ""
    return {
        "user": _abs_user_payload(user, token),
        "userDefaultLibraryId": LIBRARY_ID,
        "ereaderDevices": [],
        "serverSettings": _abs_server_settings(),
    }


@router.get("/api/me")
def abs_me(request: Request, user: dict[str, Any] = Depends(require_user)):
    token = extract_token_from_request(request) or ""
    return _abs_user_payload(user, token)


@router.get("/api/libraries")
def abs_libraries(user: dict[str, Any] = Depends(require_user)):
    return {
        "libraries": [
            {
                "id": LIBRARY_ID,
                "name": "Lantern",
                "folders": [{"id": "lantern-folder-1", "fullPath": "/archives", "libraryId": LIBRARY_ID}],
                "displayOrder": 1,
                "icon": "audiobookshelf",
                "mediaType": "book",
                "provider": "audible",
                "settings": {
                    "coverAspectRatio": 1,
                    "disableWatcher": True,
                    "skipMatchingMediaWithAsin": False,
                    "skipMatchingMediaWithIsbn": False,
                },
                "createdAt": int(time.time() * 1000),
                "lastUpdate": int(time.time() * 1000),
            }
        ]
    }


@router.get("/api/libraries/{lib_id}")
def abs_library_detail(lib_id: str, user: dict[str, Any] = Depends(require_user)):
    return {
        "id": LIBRARY_ID,
        "name": "Lantern",
        "folders": [{"id": "lantern-folder-1", "fullPath": "/archives", "libraryId": LIBRARY_ID}],
        "displayOrder": 1,
        "icon": "audiobookshelf",
        "mediaType": "book",
        "provider": "audible",
        "settings": {"coverAspectRatio": 1, "disableWatcher": True},
        "filterdata": {},
    }


@router.get("/api/libraries/{lib_id}/items")
def abs_library_items(
    lib_id: str,
    request: Request,
    limit: int = Query(default=100),
    page: int = Query(default=0),
    filter: str = Query(default=""),
    user: dict[str, Any] = Depends(require_user),
):
    token = extract_token_from_request(request)
    ctx = _library_ctx(user)
    cards = _apply_filter(ctx, filter, user)
    items = [_ctx_item(ctx, c, token) for c in cards]
    total = len(items)
    if limit > 0:
        start = page * limit
        items = items[start : start + limit]
    return {
        "results": items,
        "total": total,
        "limit": limit,
        "page": page,
        "sortBy": "media.metadata.title",
        "sortDesc": False,
        "filterBy": filter or "all",
        "mediaType": "book",
        "minified": False,
        "collapseseries": False,
        "include": "",
    }


@router.get("/api/libraries/{lib_id}/personalized")
def abs_library_personalized(lib_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    token = extract_token_from_request(request)
    cards = CardFilter(user).apply(build_library())
    items = [_card_to_abs_item(c, token=token, expanded=False) for c in cards]
    return [
        {
            "id": "recently-added",
            "label": "Recently Added",
            "labelStringKey": "LabelRecentlyAdded",
            "type": "book",
            "entities": items,
            "category": "recent",
        }
    ]


@router.get("/api/items/{item_id}")
def abs_item_detail(item_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    card = check_card(user, get_card_by_slug(item_id), "Item not found")
    token = extract_token_from_request(request)
    return _card_to_abs_item(card, token=token, expanded=True, series_names=_library_ctx(user)["series_by_slug"].get(item_id))


@router.get("/api/items/{item_id}/cover")
def abs_item_cover(item_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    card = check_card(user, get_card_by_slug(item_id), "Item not found")
    cover = card.get("coverUrl") or ""
    if cover.startswith("/api/card-art/"):
        target = card_overrides.art_path(cover.removeprefix("/api/card-art/"))
    else:
        target = cache_image(cover.removeprefix("/cache/"))
    response = build_range_response(request, target or ASSETS_DIR / "icon.svg")
    response.headers.update(IMAGE_HEADERS)
    return response


@router.post("/api/items/{item_id}/play")
async def abs_item_play(item_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    enforce_rest(user)
    card = check_card(user, get_card_by_slug(item_id), "Item not found")

    try:
        body = await request.json()
    except Exception:
        body = {}

    device_info = body.get("deviceInfo") if isinstance(body, dict) else None
    if not isinstance(device_info, dict):
        device_info = {}
    client_name = text(device_info.get("clientName") or request.headers.get("user-agent", "Audiobookshelf Client"), 50)
    device_id = text(device_info.get("deviceId"), 100)
    token = extract_token_from_request(request)
    abs_item = _card_to_abs_item(card, token=token, expanded=True)
    media = abs_item["media"]

    session_id = f"abs-{uuid.uuid4().hex[:16]}"
    now = time.time()
    ip = get_client_ip(request)

    with get_db() as db:
        prog = db.execute(
            "SELECT position_sec, track_num FROM playback_progress WHERE user_id = ? AND card_slug = ?",
            (user["id"], item_id),
        ).fetchone()
        current_time = float(prog["position_sec"]) if prog else 0.0
        track_num = int(prog["track_num"]) if prog else 1
        track_obj = next((t for t in card["tracks"] if t["num"] == track_num), card["tracks"][0] if card["tracks"] else None)

        db.execute(
            """
            INSERT OR REPLACE INTO active_streams
            (session_id, user_id, username, card_slug, card_title, track_num, track_title, client_name, device_id, ip_address, position_sec, duration_sec, state, started_at, last_heartbeat_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'playing', ?, ?)
            """,
            (
                session_id,
                user["id"],
                user["username"],
                item_id,
                media["metadata"]["title"],
                track_num,
                track_obj["title"] if track_obj else "",
                client_name,
                device_id,
                ip,
                current_time,
                media["duration"],
                now,
                now,
            ),
        )

    with get_db() as db:
        db.execute("DELETE FROM abs_sessions WHERE created_at < ?", (now - SESSION_TTL_SECONDS,))
        db.execute(
            "INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at, sign_in_key) "
            "VALUES (?, ?, ?, ?, ?, ?)",
            (session_id, user["id"], item_id, media["duration"], now, user.get("session_key")),
        )

    log_activity(
        "stream_start",
        user_id=user["id"],
        username=user["username"],
        card_slug=item_id,
        card_title=media["metadata"]["title"],
        track_num=1,
        client_name=client_name,
        ip_address=ip,
        details={"protocol": "audiobookshelf", "sessionId": session_id},
    )

    return {
        "id": session_id,
        "userId": user["id"],
        "libraryId": LIBRARY_ID,
        "libraryItemId": item_id,
        "episodeId": None,
        "mediaType": "book",
        "mediaMetadata": media["metadata"],
        "chapters": media["chapters"],
        "displayTitle": media["metadata"]["title"],
        "displayAuthor": media["metadata"]["authorName"],
        "coverPath": media["coverPath"],
        "duration": media["duration"],
        "playMethod": 0,  # DirectPlay
        "mediaPlayer": "exo-player",
        "deviceInfo": device_info,
        "serverVersion": ABS_VERSION,
        "currentTime": current_time,
        "startedAt": int(now * 1000),
        "updatedAt": int(now * 1000),
        "audioTracks": media["tracks"],
        "libraryItem": abs_item,
    }


@router.post("/api/session/{session_id}/sync")
async def abs_session_sync(session_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    enforce_rest(user)
    try:
        body = await request.json()
    except Exception:
        body = {}
    if not isinstance(body, dict):
        body = {}

    # None when the app sent no usable place: the stored one stays.
    current_time = seconds(body.get("currentTime"))
    # Clients send seconds listened since the last sync.
    listened = max(0.0, min(3600.0, number(body.get("timeListened")) or 0.0))
    now = time.time()
    with get_db() as db:
        row = db.execute(
            "SELECT card_slug, duration_sec FROM abs_sessions WHERE session_id = ? AND user_id = ?",
            (session_id, user["id"]),
        ).fetchone()
        if row and not _visible_card(user, row["card_slug"]):
            raise HTTPException(status_code=404, detail="Item not found")
        if row:
            if listened > 0:
                card = get_card_by_slug(row["card_slug"])
                record_listen(
                    db,
                    user=user,
                    session_key=session_id,
                    card_slug=row["card_slug"],
                    card_title=(card["card"].get("Title") if card else None) or "",
                    track_num=None,
                    client_name=request.headers.get("user-agent", "Audiobookshelf Client")[:60],
                    ip_address=get_client_ip(request),
                    listen_sec=listened,
                    now=now,
                )
            db.execute(
                "UPDATE active_streams SET position_sec = COALESCE(?, position_sec), last_heartbeat_at = ?, state = 'playing' WHERE session_id = ? AND user_id = ?",
                (current_time, now, session_id, user["id"]),
            )
            dur = row["duration_sec"]
            finished = None if current_time is None else dur > 0 and current_time >= dur - 2
            _upsert_progress(db, user, row["card_slug"], current_time, dur, finished, now=now)
    return {"ok": True}


@router.post("/api/session/{session_id}/close")
def abs_session_close(session_id: str, user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        db.execute("DELETE FROM active_streams WHERE session_id = ? AND user_id = ?", (session_id, user["id"]))
    return {"ok": True}


@router.get("/api/me/progress/{item_id}")
def abs_get_progress(item_id: str, user: dict[str, Any] = Depends(require_user)):
    if not _visible_card(user, item_id):
        raise HTTPException(status_code=404, detail="Progress not found")
    with get_db() as db:
        p = db.execute(
            "SELECT * FROM playback_progress WHERE user_id = ? AND card_slug = ?",
            (user["id"], item_id),
        ).fetchone()
    if not p:
        raise HTTPException(status_code=404, detail="Progress not found")
    return _progress_json(user, p)


@router.patch("/api/me/progress/{item_id}")
@router.post("/api/me/progress/{item_id}")
async def abs_update_progress(item_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    if not _visible_card(user, item_id):
        raise HTTPException(status_code=404, detail="Item not found")
    try:
        body = await request.json()
    except Exception:
        body = {}
    if not isinstance(body, dict):
        body = {}
    with get_db() as db:
        _upsert_progress_from_payload(db, user, item_id, body)
    return {"ok": True}


@router.get("/api/items/{item_id}/file/{ino}")
@router.get("/api/items/{item_id}/file/{ino}/download")
def abs_item_file_stream(item_id: str, ino: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    # ino is formatted as "{slug}-{track_num}"
    prefix = f"{item_id}-"
    if ino.startswith(prefix) and ino[len(prefix) :].isdigit():
        track_num = int(ino[len(prefix) :])
    elif ino.isdigit():
        track_num = int(ino)
    else:
        raise HTTPException(status_code=404, detail="Audio file not found")

    ensure_listenable(user, item_id)
    proxied = abs_cards.proxy_track(item_id, track_num, request.headers.get("range"))
    if proxied:
        return proxied[2]
    result = ensure_audio_extracted(item_id, track_num)
    if not result:
        raise HTTPException(status_code=404, detail="Audio track not found")
    _, _, audio_file = result
    return build_range_response(request, audio_file)


@router.get("/api/abs/stream/{slug}/{track_num}")
def abs_stream_audio(slug: str, track_num: int, request: Request, user: dict[str, Any] = Depends(require_user)):
    ensure_listenable(user, slug)
    proxied = abs_cards.proxy_track(slug, track_num, request.headers.get("range"))
    if proxied:
        return proxied[2]
    result = ensure_audio_extracted(slug, track_num)
    if not result:
        raise HTTPException(status_code=404, detail="Audio track not found")
    _, _, audio_file = result
    return build_range_response(request, audio_file)


# AudioBooth plays from here without an auth header; the random session id is the credential.
@router.get("/public/session/{session_id}/track/{index}")
def abs_session_track(session_id: str, index: int, request: Request):
    with get_db() as db:
        row = db.execute(
            """
            SELECT s.card_slug, u.id, u.username, u.role, u.is_server_admin FROM abs_sessions s JOIN users u ON u.id = s.user_id
            WHERE s.session_id = ? AND s.created_at >= ? AND u.is_active = 1
            """,
            (session_id, time.time() - SESSION_TTL_SECONDS),
        ).fetchone()
    if row:
        # Resolve the household role first, so a child's rules apply on this header-less route too.
        with get_db() as db:
            owner = _with_household(db, dict(row), None)
        ensure_listenable(owner, row["card_slug"])
    card = get_card_by_slug(row["card_slug"]) if row else None
    if not card or not 1 <= index <= len(card["tracks"]):
        raise HTTPException(status_code=404, detail="Audio track not found")

    proxied = abs_cards.proxy_track(row["card_slug"], card["tracks"][index - 1]["num"], request.headers.get("range"))
    if proxied:
        return proxied[2]
    result = ensure_audio_extracted(row["card_slug"], card["tracks"][index - 1]["num"])
    if not result:
        raise HTTPException(status_code=404, detail="Audio track not found")
    _, _, audio_file = result
    return build_range_response(request, audio_file)


# ---------------------------------------------------------------------------
# Shared helpers for the browse, collection, playlist and stats endpoints.
# ---------------------------------------------------------------------------

DAY_NAMES = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"]
SERIES_PREF_KEY = "abs_series_hidden"


def _b64(value: str) -> str:
    return base64.urlsafe_b64encode(value.encode()).decode().rstrip("=")


def _unb64(value: str) -> str | None:
    value = urllib.parse.unquote(value or "")
    padded = value + "=" * (-len(value) % 4)
    for decode in (base64.b64decode, base64.urlsafe_b64decode):
        try:
            return decode(padded).decode()
        except Exception:
            continue
    return None


def _author_id(name: str) -> str:
    return "aut_" + _b64(name)


def _series_id(name: str) -> str:
    return "ser_" + _b64(name)


def _collection_id(key: str) -> str:
    return "col_" + _b64(key)


def _author_name(card: dict[str, Any]) -> str:
    return (card.get("card") or {}).get("Author") or "Unknown Author"


def _title(card: dict[str, Any]) -> str:
    return (card.get("card") or {}).get("Title") or card["archiveName"]


def _ms(ts: float | None) -> int:
    return int((ts or 0) * 1000)


def _library_ctx(user: dict[str, Any] | None = None) -> dict[str, Any]:
    """Cards plus the visible collections; collections double as series.

    Pass the signed-in user so a kid with parent controls only gets the cards they may see.
    """
    cards = build_library()
    filtered = False
    if user is not None:
        flt = CardFilter(user)
        filtered = flt.active
        cards = flt.apply(cards)
    with get_db() as db:
        cols = [c for c in collection_store.all_collections(db, cards) if not c["hidden"] and (c["slugs"] or not filtered)]
    series_by_slug: dict[str, list[str]] = {}
    for col in cols:
        for slug in col["slugs"]:
            series_by_slug.setdefault(slug, []).append(col["name"])
    return {
        "cards": cards,
        "by_slug": {c["slug"]: c for c in cards},
        "collections": cols,
        "series_by_slug": series_by_slug,
    }


def _ctx_item(ctx: dict[str, Any], card: dict[str, Any], token: str | None, expanded: bool = False) -> dict[str, Any]:
    return _card_to_abs_item(card, token=token, expanded=expanded, series_names=ctx["series_by_slug"].get(card["slug"]))


def _ctx_items(ctx: dict[str, Any], slugs: list[str], token: str | None, expanded: bool = False) -> list[dict[str, Any]]:
    return [_ctx_item(ctx, ctx["by_slug"][s], token, expanded) for s in slugs if s in ctx["by_slug"]]


def _find_series(ctx: dict[str, Any], series_id: str) -> dict[str, Any] | None:
    return next((c for c in ctx["collections"] if _series_id(c["name"]) == series_id), None)


def _find_collection(ctx: dict[str, Any], collection_id: str) -> dict[str, Any] | None:
    return next((c for c in ctx["collections"] if _collection_id(c["key"]) == collection_id), None)


def _apply_filter(ctx: dict[str, Any], filt: str, user: dict[str, Any]) -> list[dict[str, Any]]:
    """ABS filter strings look like "authors.<base64 id>"."""
    cards = ctx["cards"]
    if not filt or filt == "all" or "." not in filt:
        return cards
    group, _, raw = filt.partition(".")
    value = _unb64(raw)
    if value is None:
        return cards
    if group == "authors":
        return [c for c in cards if _author_id(_author_name(c)) == value]
    if group == "series":
        col = _find_series(ctx, value)
        return [c for c in cards if col and c["slug"] in col["slugs"]]
    if group == "collections":
        col = _find_collection(ctx, value)
        return [c for c in cards if col and c["slug"] in col["slugs"]]
    if group in ("genres", "tags"):
        return [c for c in cards if (c.get("card") or {}).get("Category") == value]
    if group == "languages":
        return [c for c in cards if (c.get("card") or {}).get("Languages", "en") == value]
    if group == "narrators":
        return []
    if group == "progress":
        with get_db() as db:
            rows = {
                r["card_slug"]: r
                for r in db.execute("SELECT * FROM playback_progress WHERE user_id = ?", (user["id"],))
            }
        if value == "finished":
            return [c for c in cards if c["slug"] in rows and rows[c["slug"]]["is_finished"]]
        if value == "in-progress":
            return [c for c in cards if c["slug"] in rows and not rows[c["slug"]]["is_finished"]]
        if value == "not-started":
            return [c for c in cards if c["slug"] not in rows]
        if value == "not-finished":
            return [c for c in cards if c["slug"] not in rows or not rows[c["slug"]]["is_finished"]]
    return cards


def _author_json(name: str, num_books: int) -> dict[str, Any]:
    parts = name.rsplit(" ", 1)
    return {
        "id": _author_id(name),
        "asin": None,
        "name": name,
        "description": None,
        "imagePath": None,
        "libraryId": LIBRARY_ID,
        "addedAt": 0,
        "updatedAt": 0,
        "numBooks": num_books,
        "lastFirst": f"{parts[1]}, {parts[0]}" if len(parts) == 2 else name,
    }


def _authors(ctx: dict[str, Any]) -> dict[str, list[dict[str, Any]]]:
    out: dict[str, list[dict[str, Any]]] = {}
    for c in ctx["cards"]:
        out.setdefault(_author_name(c), []).append(c)
    return dict(sorted(out.items(), key=lambda kv: kv[0].casefold()))


def _series_json(col: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": _series_id(col["name"]),
        "name": col["name"],
        "nameIgnorePrefix": col["name"],
        "description": None,
        "addedAt": 0,
        "updatedAt": 0,
        "libraryId": LIBRARY_ID,
    }


def _series_list_json(ctx: dict[str, Any], col: dict[str, Any], token: str | None) -> dict[str, Any]:
    books = _ctx_items(ctx, col["slugs"], token)
    return {
        "id": _series_id(col["name"]),
        "name": col["name"],
        "nameIgnorePrefix": col["name"],
        "nameIgnorePrefixSort": col["name"],
        "type": "series",
        "books": books,
        "addedAt": 0,
        "totalDuration": sum(b["media"]["duration"] for b in books),
    }


def _collection_json(ctx: dict[str, Any], col: dict[str, Any], token: str | None) -> dict[str, Any]:
    return {
        "id": _collection_id(col["key"]),
        "libraryId": LIBRARY_ID,
        "name": col["name"],
        "description": None,
        "cover": None,
        "coverFullPath": None,
        "books": _ctx_items(ctx, col["slugs"], token, expanded=True),
        "lastUpdate": 0,
        "createdAt": 0,
    }


def _upsert_progress(
    db: Any,
    user: dict[str, Any],
    slug: str,
    current_time: float | None,
    duration: float | None,
    finished: bool | None,
    hide: bool | None = None,
    now: float | None = None,
) -> None:
    """Insert or update progress; None leaves a stored value as it is."""
    db.execute(
        """
        INSERT INTO playback_progress
        (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at, hide_from_continue)
        VALUES (?, ?, 1, COALESCE(?, 0), COALESCE(?, 0), COALESCE(?, 0), ?, COALESCE(?, 0))
        ON CONFLICT(user_id, card_slug) DO UPDATE SET
            position_sec = COALESCE(?, position_sec),
            total_sec = COALESCE(?, total_sec),
            is_finished = COALESCE(?, is_finished),
            hide_from_continue = COALESCE(?, hide_from_continue),
            updated_at = excluded.updated_at
        """,
        (
            user["id"], slug,
            current_time, duration, None if finished is None else int(finished), now or time.time(),
            None if hide is None else int(hide),
            current_time, duration, None if finished is None else int(finished), None if hide is None else int(hide),
        ),
    )


def _upsert_progress_from_payload(db: Any, user: dict[str, Any], slug: str, body: dict[str, Any]) -> None:
    current_time = seconds(body.get("currentTime"))
    duration = seconds(body.get("duration"))
    share = number(body.get("progress"))
    if current_time is None and duration and share is not None:
        current_time = duration * min(1.0, max(0.0, share))
    finished = bool(body["isFinished"]) if "isFinished" in body else None
    hide = bool(body["hideFromContinueListening"]) if "hideFromContinueListening" in body else None
    _upsert_progress(db, user, slug, current_time, duration, finished, hide)


def _session_json(row: Any, ctx: dict[str, Any], user: dict[str, Any]) -> dict[str, Any]:
    card = ctx["by_slug"].get(row["card_slug"])
    item = _ctx_item(ctx, card, None) if card else None
    media = item["media"] if item else {}
    meta = media.get("metadata") or {"title": row["card_title"]}
    started = dt.datetime.fromtimestamp(row["started_at"])
    return {
        "id": f"ls-{row['id']}",
        "userId": user["id"],
        "libraryId": LIBRARY_ID,
        "libraryItemId": row["card_slug"],
        "bookId": f"med-{row['card_slug']}",
        "episodeId": None,
        "mediaType": "book",
        "mediaMetadata": meta,
        "chapters": media.get("chapters") or [],
        "displayTitle": meta.get("title") or row["card_title"],
        "displayAuthor": meta.get("authorName") or "",
        "coverPath": media.get("coverPath"),
        "duration": media.get("duration") or 0,
        "playMethod": 0,
        "mediaPlayer": "",
        "deviceInfo": {"clientName": row["client_name"], "deviceName": row["device_name"], "ipAddress": row["ip_address"]},
        "serverVersion": ABS_VERSION,
        "date": started.strftime("%Y-%m-%d"),
        "dayOfWeek": DAY_NAMES[started.weekday()],
        "timeListening": row["listen_sec"],
        "startTime": 0,
        "currentTime": 0,
        "startedAt": _ms(row["started_at"]),
        "updatedAt": _ms(row["last_at"]),
    }


def _user_sessions(user: dict[str, Any]) -> list[Any]:
    """The user's listening history, without books the household has not been given."""
    with get_db() as db:
        rows = db.execute(
            "SELECT * FROM play_sessions WHERE user_id = ? ORDER BY last_at DESC",
            (user["id"],),
        ).fetchall()
    cards = build_library()
    flt = CardFilter(user)
    hidden = {c["slug"] for c in cards if not flt.is_shared(c["slug"])}
    return [r for r in rows if r["card_slug"] not in hidden]


def _require_card(user: dict[str, Any] | None, item_id: str) -> dict[str, Any]:
    card = get_card_by_slug(item_id)
    if user is not None:
        return check_card(user, card, "Item not found")
    if not card:
        raise HTTPException(status_code=404, detail="Item not found")
    return card


async def _json_body(request: Request) -> Any:
    try:
        return await request.json()
    except Exception:
        return {}


def _ok() -> PlainTextResponse:
    return PlainTextResponse("OK")


def _paged(results: list[Any], limit: int, page: int) -> tuple[list[Any], int]:
    total = len(results)
    if limit > 0:
        results = results[page * limit : page * limit + limit]
    return results, total


# ---------------------------------------------------------------------------
# Search, authors, series, narrators
# ---------------------------------------------------------------------------


@router.get("/api/libraries/{lib_id}/search")
def abs_library_search(
    lib_id: str,
    request: Request,
    q: str = Query(default=""),
    limit: int = Query(default=12),
    user: dict[str, Any] = Depends(require_user),
):
    token = extract_token_from_request(request)
    ctx = _library_ctx(user)
    query = q.strip().casefold()
    out: dict[str, list[Any]] = {"book": [], "narrators": [], "tags": [], "genres": [], "series": [], "authors": []}
    if not query:
        return out

    for c in ctx["cards"]:
        title, author = _title(c), _author_name(c)
        if query in title.casefold():
            out["book"].append({"libraryItem": _ctx_item(ctx, c, token, True), "matchKey": "title", "matchText": title})
        elif query in author.casefold():
            out["book"].append({"libraryItem": _ctx_item(ctx, c, token, True), "matchKey": "authors", "matchText": author})
        if len(out["book"]) >= limit:
            break

    for name, books in _authors(ctx).items():
        if query in name.casefold() and len(out["authors"]) < limit:
            out["authors"].append(_author_json(name, len(books)))

    for col in ctx["collections"]:
        if query in col["name"].casefold() and len(out["series"]) < limit:
            out["series"].append({"series": _series_json(col), "books": _ctx_items(ctx, col["slugs"], token)})

    categories: dict[str, int] = {}
    for c in ctx["cards"]:
        cat = (c.get("card") or {}).get("Category")
        if cat:
            categories[cat] = categories.get(cat, 0) + 1
    matches = [{"name": k, "numItems": v} for k, v in sorted(categories.items()) if query in k.casefold()][:limit]
    out["tags"] = matches
    out["genres"] = list(matches)
    return out


@router.get("/api/libraries/{lib_id}/authors")
def abs_library_authors(
    lib_id: str,
    limit: int = Query(default=0),
    page: int = Query(default=0),
    user: dict[str, Any] = Depends(require_user),
):
    authors = [_author_json(name, len(books)) for name, books in _authors(_library_ctx(user)).items()]
    if limit <= 0:
        return {"authors": authors}
    results, total = _paged(authors, limit, page)
    return {"results": results, "total": total, "limit": limit, "page": page, "sortBy": "name", "sortDesc": False, "filterBy": "", "include": ""}


@router.get("/api/authors/{author_id}")
def abs_author_detail(
    author_id: str,
    request: Request,
    include: str = Query(default=""),
    user: dict[str, Any] = Depends(require_user),
):
    ctx = _library_ctx(user)
    match = next(((n, b) for n, b in _authors(ctx).items() if _author_id(n) == author_id), None)
    if not match:
        raise HTTPException(status_code=404, detail="Author not found")
    name, books = match
    out = _author_json(name, len(books))
    includes = {i.strip() for i in include.split(",")}
    token = extract_token_from_request(request)
    if "items" in includes:
        out["libraryItems"] = [_ctx_item(ctx, c, token) for c in books]
    if "series" in includes:
        slugs = {c["slug"] for c in books}
        out["series"] = [
            {"id": _series_id(col["name"]), "name": col["name"], "items": _ctx_items(ctx, [s for s in col["slugs"] if s in slugs], token)}
            for col in ctx["collections"]
            if slugs.intersection(col["slugs"])
        ]
    return out


@router.get("/api/libraries/{lib_id}/series")
def abs_library_series(
    lib_id: str,
    request: Request,
    limit: int = Query(default=0),
    page: int = Query(default=0),
    user: dict[str, Any] = Depends(require_user),
):
    token = extract_token_from_request(request)
    ctx = _library_ctx(user)
    results, total = _paged(ctx["collections"], limit, page)
    return {
        "results": [_series_list_json(ctx, col, token) for col in results],
        "total": total,
        "limit": limit,
        "page": page,
        "sortBy": "name",
        "sortDesc": False,
        "filterBy": "all",
        "minified": False,
        "include": "",
    }


@router.get("/api/series/{series_id}")
def abs_series_detail(series_id: str, include: str = Query(default=""), user: dict[str, Any] = Depends(require_user)):
    col = _find_series(_library_ctx(user), series_id)
    if not col:
        raise HTTPException(status_code=404, detail="Series not found")
    out = _series_json(col)
    if "progress" in include.split(","):
        with get_db() as db:
            rows = db.execute(
                f"SELECT card_slug, is_finished FROM playback_progress WHERE user_id = ? AND card_slug IN ({','.join('?' * len(col['slugs']))})",
                (user["id"], *col["slugs"]),
            ).fetchall() if col["slugs"] else []
        finished = [r["card_slug"] for r in rows if r["is_finished"]]
        out["progress"] = {
            "libraryItemIds": col["slugs"],
            "libraryItemIdsFinished": finished,
            "isFinished": bool(col["slugs"]) and len(finished) == len(col["slugs"]),
        }
    return out


@router.get("/api/libraries/{lib_id}/narrators")
def abs_library_narrators(lib_id: str, user: dict[str, Any] = Depends(require_user)):
    # Lantern books carry no narrator data.
    return {"narrators": []}


# ---------------------------------------------------------------------------
# Collections: the same collections Lantern shows; changing them needs an admin.
# ---------------------------------------------------------------------------


def _collection_or_404(ctx: dict[str, Any], collection_id: str) -> dict[str, Any]:
    col = _find_collection(ctx, collection_id)
    if not col:
        raise HTTPException(status_code=404, detail="Collection not found")
    return col


def _collection_by_key(key: str, token: str | None) -> dict[str, Any]:
    ctx = _library_ctx()
    col = next((c for c in ctx["collections"] if c["key"] == key), None)
    if not col:
        raise HTTPException(status_code=404, detail="Collection not found")
    return _collection_json(ctx, col, token)


@router.get("/api/libraries/{lib_id}/collections")
def abs_library_collections(
    lib_id: str,
    request: Request,
    limit: int = Query(default=0),
    page: int = Query(default=0),
    user: dict[str, Any] = Depends(require_user),
):
    token = extract_token_from_request(request)
    ctx = _library_ctx(user)
    results, total = _paged(ctx["collections"], limit, page)
    return {
        "results": [_collection_json(ctx, c, token) for c in results],
        "total": total,
        "limit": limit,
        "page": page,
        "sortDesc": False,
        "filterBy": "all",
        "minified": False,
        "include": "",
    }


@router.get("/api/collections")
def abs_collections(request: Request, user: dict[str, Any] = Depends(require_user)):
    token = extract_token_from_request(request)
    ctx = _library_ctx(user)
    return {"collections": [_collection_json(ctx, c, token) for c in ctx["collections"]]}


@router.post("/api/collections")
async def abs_create_collection(request: Request, admin: dict[str, Any] = Depends(require_admin)):
    body = await _json_body(request)
    out = create_collection_row(body.get("name") or "", list(body.get("books") or []), admin)
    return _collection_by_key(out["key"], extract_token_from_request(request))


@router.get("/api/collections/{collection_id}")
def abs_collection_detail(collection_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    ctx = _library_ctx(user)
    return _collection_json(ctx, _collection_or_404(ctx, collection_id), extract_token_from_request(request))


@router.patch("/api/collections/{collection_id}")
async def abs_update_collection(collection_id: str, request: Request, admin: dict[str, Any] = Depends(require_admin)):
    body = await _json_body(request)
    col = _collection_or_404(_library_ctx(), collection_id)
    books = body.get("books")
    out = update_collection(col["key"], UpdateCollection(name=body.get("name"), slugs=list(books) if books is not None else None), admin)
    return _collection_by_key(out["key"], extract_token_from_request(request))


@router.delete("/api/collections/{collection_id}")
def abs_delete_collection(collection_id: str, admin: dict[str, Any] = Depends(require_admin)):
    col = _collection_or_404(_library_ctx(), collection_id)
    delete_collection(col["key"], admin)
    return _ok()


@router.post("/api/collections/{collection_id}/book")
async def abs_collection_add_book(collection_id: str, request: Request, admin: dict[str, Any] = Depends(require_admin)):
    body = await _json_body(request)
    col = _collection_or_404(_library_ctx(), collection_id)
    slug = body.get("id") or ""
    _require_card(None, slug)
    if slug in col["slugs"]:
        raise HTTPException(status_code=400, detail="Book already in collection")
    out = update_collection(col["key"], UpdateCollection(slugs=col["slugs"] + [slug]), admin)
    return _collection_by_key(out["key"], extract_token_from_request(request))


@router.delete("/api/collections/{collection_id}/book/{item_id}")
def abs_collection_remove_book(collection_id: str, item_id: str, request: Request, admin: dict[str, Any] = Depends(require_admin)):
    col = _collection_or_404(_library_ctx(), collection_id)
    key = col["key"]
    if item_id in col["slugs"]:
        key = update_collection(key, UpdateCollection(slugs=[s for s in col["slugs"] if s != item_id]), admin)["key"]
    return _collection_by_key(key, extract_token_from_request(request))


# ---------------------------------------------------------------------------
# Playlists: per user.
# ---------------------------------------------------------------------------


def _playlist_json(db: Any, row: Any, ctx: dict[str, Any], token: str | None) -> dict[str, Any]:
    slugs = [
        r["card_slug"]
        for r in db.execute(
            "SELECT card_slug FROM abs_playlist_items WHERE playlist_id = ? ORDER BY position, added_at",
            (row["id"],),
        )
    ]
    return {
        "id": row["id"],
        "libraryId": LIBRARY_ID,
        "userId": row["user_id"],
        "name": row["name"],
        "description": row["description"],
        "coverPath": None,
        "items": [
            {"libraryItemId": s, "episodeId": None, "libraryItem": _ctx_item(ctx, ctx["by_slug"][s], token, expanded=True)}
            for s in slugs
            if s in ctx["by_slug"]
        ],
        "lastUpdate": _ms(row["updated_at"]),
        "createdAt": _ms(row["created_at"]),
    }


def _user_playlists(user: dict[str, Any], token: str | None) -> list[dict[str, Any]]:
    ctx = _library_ctx(user)
    with get_db() as db:
        rows = db.execute("SELECT * FROM abs_playlists WHERE user_id = ? ORDER BY name COLLATE NOCASE", (user["id"],)).fetchall()
        return [_playlist_json(db, r, ctx, token) for r in rows]


def _playlist_row(db: Any, user: dict[str, Any], playlist_id: str) -> Any:
    row = db.execute("SELECT * FROM abs_playlists WHERE id = ? AND user_id = ?", (playlist_id, user["id"])).fetchone()
    if not row:
        raise HTTPException(status_code=404, detail="Playlist not found")
    return row


def _set_playlist_items(db: Any, playlist_id: str, slugs: list[str]) -> None:
    now = time.time()
    db.execute("DELETE FROM abs_playlist_items WHERE playlist_id = ?", (playlist_id,))
    db.executemany(
        "INSERT INTO abs_playlist_items (playlist_id, card_slug, position, added_at) VALUES (?, ?, ?, ?)",
        [(playlist_id, s, i, now) for i, s in enumerate(dict.fromkeys(slugs))],
    )
    db.execute("UPDATE abs_playlists SET updated_at = ? WHERE id = ?", (now, playlist_id))


def _playlist_slugs(db: Any, playlist_id: str) -> list[str]:
    return [
        r["card_slug"]
        for r in db.execute("SELECT card_slug FROM abs_playlist_items WHERE playlist_id = ? ORDER BY position, added_at", (playlist_id,))
    ]


def _visible_card(user: dict[str, Any], slug: str | None) -> dict[str, Any] | None:
    """The card, or None when it is missing or this user may not see it."""
    card = get_card_by_slug(slug) if slug else None
    return card if card and card_allowed(user, card) else None


def _visible_checker(user: dict[str, Any]) -> Any:
    """A `slug -> bool` test for many items: one filter and one library scan for the whole request."""
    flt = CardFilter(user)
    by_slug = {c["slug"]: c for c in build_library()}
    return lambda slug: bool(slug) and slug in by_slug and flt.allows(by_slug[slug])


def _item_ids(user: dict[str, Any], items: Any) -> list[str]:
    out = []
    visible = _visible_checker(user)
    for it in items or []:
        slug = it.get("libraryItemId") if isinstance(it, dict) else it
        if slug and visible(slug):
            out.append(slug)
    return out


def _playlist_response(user: dict[str, Any], playlist_id: str, token: str | None) -> dict[str, Any]:
    ctx = _library_ctx(user)
    with get_db() as db:
        return _playlist_json(db, _playlist_row(db, user, playlist_id), ctx, token)


@router.get("/api/libraries/{lib_id}/playlists")
def abs_library_playlists(
    lib_id: str,
    request: Request,
    limit: int = Query(default=0),
    page: int = Query(default=0),
    user: dict[str, Any] = Depends(require_user),
):
    results, total = _paged(_user_playlists(user, extract_token_from_request(request)), limit, page)
    return {"results": results, "total": total, "limit": limit, "page": page}


@router.get("/api/playlists")
def abs_playlists(request: Request, user: dict[str, Any] = Depends(require_user)):
    return {"playlists": _user_playlists(user, extract_token_from_request(request))}


@router.post("/api/playlists")
async def abs_create_playlist(request: Request, user: dict[str, Any] = Depends(require_user)):
    body = await _json_body(request)
    name = " ".join(str(body.get("name") or "").split())
    if not name:
        raise HTTPException(status_code=400, detail="Invalid playlist data")
    playlist_id = f"pl_{uuid.uuid4().hex[:16]}"
    now = time.time()
    with get_db() as db:
        db.execute(
            "INSERT INTO abs_playlists (id, user_id, name, description, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            (playlist_id, user["id"], name[:100], body.get("description"), now, now),
        )
        _set_playlist_items(db, playlist_id, _item_ids(user, body.get("items")))
    return _playlist_response(user, playlist_id, extract_token_from_request(request))


@router.get("/api/playlists/{playlist_id}")
def abs_playlist_detail(playlist_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    return _playlist_response(user, playlist_id, extract_token_from_request(request))


@router.patch("/api/playlists/{playlist_id}")
async def abs_update_playlist(playlist_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    body = await _json_body(request)
    with get_db() as db:
        _playlist_row(db, user, playlist_id)
        name = " ".join(str(body.get("name") or "").split())
        if name:
            db.execute("UPDATE abs_playlists SET name = ? WHERE id = ?", (name[:100], playlist_id))
        if "description" in body:
            db.execute("UPDATE abs_playlists SET description = ? WHERE id = ?", (body.get("description"), playlist_id))
        if body.get("items") is not None:
            _set_playlist_items(db, playlist_id, _item_ids(user, body["items"]))
        db.execute("UPDATE abs_playlists SET updated_at = ? WHERE id = ?", (time.time(), playlist_id))
    return _playlist_response(user, playlist_id, extract_token_from_request(request))


@router.delete("/api/playlists/{playlist_id}")
def abs_delete_playlist(playlist_id: str, user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        _playlist_row(db, user, playlist_id)
        db.execute("DELETE FROM abs_playlist_items WHERE playlist_id = ?", (playlist_id,))
        db.execute("DELETE FROM abs_playlists WHERE id = ?", (playlist_id,))
    return _ok()


@router.post("/api/playlists/{playlist_id}/item")
async def abs_playlist_add_item(playlist_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    body = await _json_body(request)
    slug = body.get("libraryItemId") or ""
    _require_card(user, slug)
    with get_db() as db:
        _playlist_row(db, user, playlist_id)
        slugs = _playlist_slugs(db, playlist_id)
        if slug in slugs:
            raise HTTPException(status_code=400, detail="Item already in playlist")
        _set_playlist_items(db, playlist_id, slugs + [slug])
    return _playlist_response(user, playlist_id, extract_token_from_request(request))


@router.delete("/api/playlists/{playlist_id}/item/{item_id}")
def abs_playlist_remove_item(playlist_id: str, item_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    ctx = _library_ctx(user)
    with get_db() as db:
        row = _playlist_row(db, user, playlist_id)
        slugs = _playlist_slugs(db, playlist_id)
        if item_id not in slugs:
            raise HTTPException(status_code=404, detail="Item not in playlist")
        _set_playlist_items(db, playlist_id, [s for s in slugs if s != item_id])
        out = _playlist_json(db, row, ctx, extract_token_from_request(request))
        # Like ABS: a playlist left empty is removed.
        if len(slugs) == 1:
            db.execute("DELETE FROM abs_playlists WHERE id = ?", (playlist_id,))
    return out


# ---------------------------------------------------------------------------
# Bookmarks
# ---------------------------------------------------------------------------


MAX_BOOKMARK_TITLE = 1000


def _bookmark_body(body: Any) -> tuple[float, str]:
    body = body if isinstance(body, dict) else {}
    t = seconds(body.get("time"))
    if t is None:
        raise HTTPException(status_code=400, detail="Invalid time")
    title = body.get("title")
    if not title or not isinstance(title, str):
        raise HTTPException(status_code=400, detail="Invalid title")
    return t, text(title, MAX_BOOKMARK_TITLE)


@router.post("/api/me/item/{item_id}/bookmark")
async def abs_create_bookmark(item_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    _require_card(user, item_id)
    t, title = _bookmark_body(await _json_body(request))
    with get_db() as db:
        db.execute(
            "INSERT OR REPLACE INTO abs_bookmarks (user_id, card_slug, time, title, created_at) VALUES (?, ?, ?, ?, ?)",
            (user["id"], item_id, t, title, time.time()),
        )
        row = db.execute(
            "SELECT * FROM abs_bookmarks WHERE user_id = ? AND card_slug = ? AND time = ?", (user["id"], item_id, t)
        ).fetchone()
    return _bookmark_json(row)


@router.patch("/api/me/item/{item_id}/bookmark")
async def abs_update_bookmark(item_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    _require_card(user, item_id)
    t, title = _bookmark_body(await _json_body(request))
    with get_db() as db:
        cur = db.execute(
            "UPDATE abs_bookmarks SET title = ? WHERE user_id = ? AND card_slug = ? AND time = ?", (title, user["id"], item_id, t)
        )
        if not cur.rowcount:
            raise HTTPException(status_code=404, detail="Bookmark not found")
        row = db.execute(
            "SELECT * FROM abs_bookmarks WHERE user_id = ? AND card_slug = ? AND time = ?", (user["id"], item_id, t)
        ).fetchone()
    return _bookmark_json(row)


@router.delete("/api/me/item/{item_id}/bookmark/{bookmark_time}")
def abs_delete_bookmark(item_id: str, bookmark_time: str, user: dict[str, Any] = Depends(require_user)):
    _require_card(user, item_id)
    t = seconds(bookmark_time)
    if t is None:
        raise HTTPException(status_code=400, detail="Invalid time")
    with get_db() as db:
        cur = db.execute("DELETE FROM abs_bookmarks WHERE user_id = ? AND card_slug = ? AND time = ?", (user["id"], item_id, t))
    if not cur.rowcount:
        raise HTTPException(status_code=404, detail="Bookmark not found")
    return _ok()


# ---------------------------------------------------------------------------
# Listening stats and sessions
# ---------------------------------------------------------------------------


@router.get("/api/me/listening-sessions")
def abs_listening_sessions(
    itemsPerPage: int = Query(default=10),
    page: int = Query(default=0),
    user: dict[str, Any] = Depends(require_user),
):
    per_page = itemsPerPage if itemsPerPage > 0 else 10
    rows = _user_sessions(user)
    ctx = _library_ctx(user)
    start = page * per_page
    return {
        "total": len(rows),
        "numPages": -(-len(rows) // per_page),
        "page": page,
        "itemsPerPage": per_page,
        "sessions": [_session_json(r, ctx, user) for r in rows[start : start + per_page]],
    }


@router.get("/api/me/listening-stats")
def abs_listening_stats(user: dict[str, Any] = Depends(require_user)):
    rows = _user_sessions(user)
    ctx = _library_ctx(user)
    today = dt.date.today().strftime("%Y-%m-%d")
    days: dict[str, float] = {}
    day_of_week: dict[str, float] = {}
    items: dict[str, dict[str, Any]] = {}
    total = 0.0
    for r in rows:
        sec = r["listen_sec"] or 0.0
        started = dt.datetime.fromtimestamp(r["started_at"])
        date = started.strftime("%Y-%m-%d")
        days[date] = days.get(date, 0.0) + sec
        dow = DAY_NAMES[started.weekday()]
        day_of_week[dow] = day_of_week.get(dow, 0.0) + sec
        total += sec
        entry = items.get(r["card_slug"])
        if not entry:
            card = ctx["by_slug"].get(r["card_slug"])
            meta = _ctx_item(ctx, card, None)["media"]["metadata"] if card else {"title": r["card_title"]}
            entry = items[r["card_slug"]] = {"id": r["card_slug"], "timeListening": 0.0, "mediaMetadata": meta}
        entry["timeListening"] += sec
    return {
        "totalTime": total,
        "items": items,
        "days": days,
        "dayOfWeek": day_of_week,
        "today": days.get(today, 0.0),
        "recentSessions": [_session_json(r, ctx, user) for r in rows[:10]],
    }


def _sync_local_session(user: dict[str, Any], session: Any, request: Request) -> dict[str, Any]:
    if not isinstance(session, dict) or not session.get("id"):
        return {"id": None, "success": False, "error": "Invalid session"}
    sid = str(session["id"])
    if len(sid) > 200:
        return {"id": None, "success": False, "error": "Invalid session"}
    slug = str(session.get("libraryItemId") or "")
    card = _visible_card(user, slug)
    if not card:
        return {"id": sid, "success": False, "error": "Library item not found"}

    now = time.time()
    updated = number(session.get("updatedAt"))  # milliseconds
    updated = min(now, max(0.0, updated / 1000)) if updated else now
    total = min(MAX_SESSION_LISTEN, max(0.0, number(session.get("timeListening")) or 0.0))
    device = session.get("deviceInfo")
    if not isinstance(device, dict):
        device = {}
    progress_synced = False
    with get_db() as db:
        prev = db.execute("SELECT time_listening FROM abs_local_sessions WHERE id = ? AND user_id = ?", (sid, user["id"])).fetchone()
        delta = total - (prev["time_listening"] if prev else 0.0)
        if delta > 0:
            record_listen(
                db,
                user=user,
                session_key=f"local-{sid}",
                card_slug=slug,
                card_title=_title(card),
                track_num=None,
                client_name=text(device.get("clientName") or request.headers.get("user-agent", "Audiobookshelf Client"), 60),
                ip_address=get_client_ip(request),
                listen_sec=delta,
                now=updated,
                device_name=text(device.get("deviceName") or device.get("model"), 60),
            )
        db.execute(
            """
            INSERT INTO abs_local_sessions (id, user_id, card_slug, time_listening, updated_at) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET time_listening = MAX(time_listening, excluded.time_listening), updated_at = excluded.updated_at
            """,
            (sid, user["id"], slug, total, updated),
        )
        # Only move progress forward in time: an old offline session must not undo newer progress.
        current = db.execute(
            "SELECT updated_at FROM playback_progress WHERE user_id = ? AND card_slug = ?", (user["id"], slug)
        ).fetchone()
        current_time = seconds(session.get("currentTime"))
        if current_time is not None and (not current or current["updated_at"] <= updated):
            duration = seconds(session.get("duration")) or 0.0
            _upsert_progress(db, user, slug, current_time, duration, duration > 0 and current_time >= duration - 2, now=updated)
            progress_synced = True
    return {"id": sid, "success": True, "progressSynced": progress_synced}


@router.post("/api/session/local")
async def abs_session_local(request: Request, user: dict[str, Any] = Depends(require_user)):
    result = _sync_local_session(user, await _json_body(request), request)
    if not result["success"]:
        raise HTTPException(status_code=404 if result["id"] else 400, detail=result["error"])
    return _ok()


@router.post("/api/session/local-all")
async def abs_session_local_all(request: Request, user: dict[str, Any] = Depends(require_user)):
    body = await _json_body(request)
    sessions = body.get("sessions") if isinstance(body, dict) else None
    if not isinstance(sessions, list):
        raise HTTPException(status_code=400, detail="Invalid request body")
    return {"results": [_sync_local_session(user, s, request) for s in sessions]}


# ---------------------------------------------------------------------------
# Progress batch and continue-listening
# ---------------------------------------------------------------------------


@router.patch("/api/me/progress/batch/update")
async def abs_batch_progress(request: Request, user: dict[str, Any] = Depends(require_user)):
    body = await _json_body(request)
    if not isinstance(body, list) or not body:
        raise HTTPException(status_code=400, detail="Missing request payload")
    visible = _visible_checker(user)
    with get_db() as db:
        for p in body:
            if isinstance(p, dict) and p.get("libraryItemId") and visible(p["libraryItemId"]):
                _upsert_progress_from_payload(db, user, p["libraryItemId"], p)
    return _ok()


@router.get("/api/me/progress/{progress_id}/remove-from-continue-listening")
def abs_remove_from_continue(progress_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    # ABS takes the media progress id; accept a library item id too.
    prefix = f"mp-{user['id']}-"
    slug = progress_id[len(prefix):] if progress_id.startswith(prefix) else progress_id
    if not _visible_card(user, slug):
        raise HTTPException(status_code=404, detail="Progress not found")
    with get_db() as db:
        cur = db.execute(
            "UPDATE playback_progress SET hide_from_continue = 1 WHERE user_id = ? AND card_slug = ?", (user["id"], slug)
        )
    if not cur.rowcount:
        raise HTTPException(status_code=404, detail="Progress not found")
    return abs_me(request, user)


def _hidden_series(db: Any, user: dict[str, Any]) -> list[str]:
    row = db.execute("SELECT value FROM user_prefs WHERE user_id = ? AND key = ?", (user["id"], SERIES_PREF_KEY)).fetchone()
    try:
        return list(json.loads(row["value"])) if row else []
    except (ValueError, TypeError):
        return []


def _set_series_hidden(user: dict[str, Any], series_id: str, hidden: bool) -> None:
    if not _find_series(_library_ctx(user), series_id):
        raise HTTPException(status_code=404, detail="Series not found")
    with get_db() as db:
        ids = [i for i in _hidden_series(db, user) if i != series_id] + ([series_id] if hidden else [])
        db.execute(
            "INSERT OR REPLACE INTO user_prefs (user_id, key, value) VALUES (?, ?, ?)",
            (user["id"], SERIES_PREF_KEY, json.dumps(ids)),
        )


@router.get("/api/me/series/{series_id}/remove-from-continue-listening")
def abs_series_remove_from_continue(series_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    _set_series_hidden(user, series_id, True)
    return abs_me(request, user)


@router.get("/api/me/series/{series_id}/readd-to-continue-listening")
def abs_series_readd_to_continue(series_id: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    _set_series_hidden(user, series_id, False)
    return abs_me(request, user)
