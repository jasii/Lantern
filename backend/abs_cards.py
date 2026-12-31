"""Cards made from Audiobookshelf books: the second card source next to the .7z archives.

Only metadata and artwork are stored here. Audio is never copied: every play is proxied from the
Audiobookshelf server (`proxy_track`), so household rules apply and that server stays private.
`build_library` merges `load_cards()` with the archive cards, so every list, search, share, collection,
shelf and stat sees them like any other card.

Tracks: one track per audio file. A book that is one big file with chapters is one track, with the
chapters kept as `chapters` marks on the card (the apps play whole files from a URL and have no way to
play a slice of one). A book with one file per chapter, when the names line up, gets the chapter titles.
"""
from __future__ import annotations

import asyncio
import json
import mimetypes
import re
import secrets
import shutil
import sqlite3
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Any

import httpx
from fastapi import HTTPException
from fastapi.responses import Response, StreamingResponse
from starlette.background import BackgroundTask

from . import abs_audio_hashes, loudness
from . import abs_source_client as remote
from . import abs_sources as sources
from .abs_source_client import AbsError
from .archives import audio_version
from .artwork import compose_card_art, needs_card_shape_fix
from .chapters import chapter_marks, chapterize
from .config import CACHE_DIR
from .db import get_db
from .icon_store import icon_path, icon_url, number_icon_bytes, number_icon_id

SOURCE_NAME = "audiobookshelf"
OVERRIDABLE = ("title", "author", "description", "category", "age", "language")
ID_PREFIX = "abs"
ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
AUDIO_EXTRA_TYPES = {".m4b": "audio/mp4", ".m4a": "audio/mp4", ".mp3": "audio/mpeg", ".opus": "audio/ogg", ".flac": "audio/flac"}


class CardExists(Exception):
    def __init__(self, slug: str) -> None:
        super().__init__("That book is already a card")
        self.slug = slug


def init_abs_cards(db: sqlite3.Connection) -> None:
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS abs_cards (
            slug TEXT PRIMARY KEY,
            card_id TEXT NOT NULL UNIQUE,
            source_id TEXT NOT NULL REFERENCES abs_sources(id) ON DELETE CASCADE,
            item_id TEXT NOT NULL,
            title TEXT NOT NULL,
            author TEXT NOT NULL DEFAULT '',
            description TEXT NOT NULL DEFAULT '',
            category TEXT NOT NULL DEFAULT '',
            age TEXT NOT NULL DEFAULT '',
            language TEXT NOT NULL DEFAULT '',
            tracks TEXT NOT NULL DEFAULT '[]',
            chapters TEXT NOT NULL DEFAULT '[]',
            duration REAL NOT NULL DEFAULT 0,
            cover_path TEXT,
            overrides TEXT NOT NULL DEFAULT '[]',
            created_at REAL NOT NULL,
            updated_at REAL NOT NULL,
            UNIQUE (source_id, item_id)
        );
        """
    )
    abs_audio_hashes.init_table(db)
    # Added later: the picture was chosen by hand (a refresh keeps it), and the icon picked for each track.
    have = {c["name"] for c in db.execute("PRAGMA table_info(abs_cards)")}
    if "cover_custom" not in have:
        db.execute("ALTER TABLE abs_cards ADD COLUMN cover_custom INTEGER NOT NULL DEFAULT 0")
    # Hidden flag, never sent to clients (MCP only): 1 = the source picture is not card-shaped, 0 = fine, NULL = not checked.
    # A picture chosen by hand has an unknown source, so those start at 0.
    if "art_needs_fix" not in have:
        db.execute("ALTER TABLE abs_cards ADD COLUMN art_needs_fix INTEGER")
        db.execute("UPDATE abs_cards SET art_needs_fix = 0 WHERE cover_custom = 1")
    if "track_icons" not in have:
        db.execute("ALTER TABLE abs_cards ADD COLUMN track_icons TEXT NOT NULL DEFAULT '{}'")
    # Set when the admin rearranged the tracks: a refresh keeps the order.
    if "custom_order" not in have:
        db.execute("ALTER TABLE abs_cards ADD COLUMN custom_order INTEGER NOT NULL DEFAULT 0")
    if "tracks_changed_at" not in have:
        db.execute("ALTER TABLE abs_cards ADD COLUMN tracks_changed_at REAL NOT NULL DEFAULT 0")
    migrate_card_ids(db)


# ---------------------------------------------------------------------------
# Reading
# ---------------------------------------------------------------------------


def get_row(db: sqlite3.Connection, slug: str) -> sqlite3.Row | None:
    return db.execute("SELECT * FROM abs_cards WHERE slug = ?", (slug,)).fetchone()


def rearranged_card(db: sqlite3.Connection, slug: str) -> dict[str, Any] | None:
    """The card when its tracks were rearranged (the finished rule differs for it), else None."""
    row = get_row(db, slug)
    return card_dict(row) if row and row["custom_order"] else None


def track_icon_ids(row: sqlite3.Row) -> dict[int, str]:
    """Track number -> icon id, for the tracks that have a chosen icon."""
    try:
        raw = json.loads(row["track_icons"] or "{}")
    except (ValueError, IndexError):
        return {}
    return {int(k): v for k, v in raw.items() if str(k).isdigit() and isinstance(v, str)}


def displayed_count(tracks: list[dict[str, Any]], chapters: list[dict[str, Any]]) -> int:
    """How many tracks Lantern shows for these stored tracks: one per chapter when a one-file book is split into
    chapter tracks (see chapters.py), else one per file. Track icons are keyed by this number."""
    return len(chapter_marks({"tracks": tracks, "chapters": chapters})) or len(tracks)


def _ext(track: dict[str, Any]) -> str:
    return mimetypes.guess_extension(track.get("mimeType") or "") or ".m4a"


def card_dict(row: sqlite3.Row) -> dict[str, Any]:
    """The same shape index_single_archive returns, so every client and route treats it like any card."""
    slug = row["slug"]
    stored = json.loads(row["tracks"] or "[]")
    tracks = []
    chapters = json.loads(row["chapters"] or "[]")
    shown = displayed_count(stored, chapters)
    changed = f"{row['tracks_changed_at']:.3f}" if row["tracks_changed_at"] else ""
    version = f"/{audio_version(changed)}" if changed and len(stored) > 1 else ""
    icons = track_icon_ids(row)
    # A track with no chosen icon shows the number icon for its displayed number (none above 100), worked out here and never stored.
    shown_icons = {n: icons.get(n) or number_icon_id(n) for n in range(1, shown + 1)}
    defaults = sorted(n for n, i in shown_icons.items() if i and n not in icons)
    # A client that gets one track per file sees the chosen icons only when that is the same list as the displayed one;
    # otherwise each file track shows the number of the file.
    same = len(stored) == shown
    for i, t in enumerate(stored):
        num = i + 1
        title = t.get("title") or f"Track {num}"
        icon = shown_icons.get(num) if same else number_icon_id(num)
        tracks.append(
            {
                "num": num,
                "title": title,
                "duration": float(t.get("duration") or 0),
                "iconUrl": icon_url(icon) if icon else None,
                # True for the number icon (not chosen), so the editor offers "remove icon" only for a chosen one.
                "iconDefault": bool(icon) and (num in defaults if same else True),
                "audioMember": None,
                "audioUrl": f"/api/audio/{slug}/{num}{version}",
                "audioFileName": f"{num} - {title}{_ext(t)}",
                "mimeType": t.get("mimeType") or "audio/mp4",
                "bytes": t.get("size") or None,
                "sha256": None,
            }
        )
    cover = row["cover_path"]
    meta = {
        "Title": row["title"],
        "Author": row["author"],
        "Description": row["description"],
        "Category": row["category"],
        "CardID": row["card_id"],
        "Languages": row["language"],
        "AgeRange": row["age"],
        "TracksChangedAt": changed,
    }
    return {
        "slug": slug,
        "archiveName": "",
        # No archive file: the audio files' sizes from Audiobookshelf stand in for it.
        "archiveSize": sum(int(t.get("size") or 0) for t in stored),
        "downloadUrl": "",
        "coverUrl": "/cache/" + "/".join(urllib.parse.quote(p) for p in (slug, cover)) if cover else None,
        "cacheRoot": slug,
        "card": {k: v for k, v in meta.items() if v != "" or k in ("Title", "CardID")},
        "tracks": tracks,
        "chapters": chapters,
        "customOrder": bool(row["custom_order"]),
        # Icons by displayed track number (chosen, else the number icon), for chapterize to put on the chapter tracks.
        "trackIcons": {n: icon_url(i) for n, i in shown_icons.items() if i},
        "trackIconDefaults": defaults,
        "manifest": {},
        "raw": {},
        "source": SOURCE_NAME,
        "sourceId": row["source_id"],
        "addedAt": row["created_at"],
    }


_last_cards: list[dict[str, Any]] = []


def load_cards_checked() -> tuple[list[dict[str, Any]], bool]:
    """(cards, ok). Only a missing table counts as "no cards". Any other failure (a locked database, say) is
    reported with ok=False and the cards last read, so the caller can leave their artwork alone."""
    global _last_cards
    try:
        with get_db() as db:
            rows = db.execute("SELECT * FROM abs_cards ORDER BY title COLLATE NOCASE, slug").fetchall()
    except sqlite3.OperationalError as exc:
        if "no such table" in str(exc):  # tables not made yet
            return [], True
        print(f"[warn] Could not read Audiobookshelf cards, using the last known list: {exc}")
        return list(_last_cards), False
    _last_cards = [card_dict(r) for r in rows]
    return list(_last_cards), True


def load_cards() -> list[dict[str, Any]]:
    return load_cards_checked()[0]


def is_abs_card(slug: str) -> bool:
    try:
        with get_db() as db:
            return get_row(db, slug) is not None
    except sqlite3.OperationalError:
        return False


# ---------------------------------------------------------------------------
# Making and changing cards
# ---------------------------------------------------------------------------


def taken_card_ids(db: sqlite3.Connection) -> set[str]:
    """Card IDs in use by either source, read cheaply (no library scan): this table, and the stamps the
    archive indexer leaves in the cache. Work it out once for a batch and pass it to create_abs_card."""
    ids = {r["card_id"] for r in db.execute("SELECT card_id FROM abs_cards")}
    # A card waiting for approval keeps its ID.
    ids |= {r["card_id"] for r in db.execute("SELECT card_id FROM card_submissions WHERE status IN ('waiting', 'deciding')")}
    for stamp in CACHE_DIR.glob("*/.stamp.json"):
        try:
            cid = (json.loads(stamp.read_text(encoding="utf-8"))["card_data"]["card"].get("CardID") or "").strip()
        except (OSError, ValueError, KeyError, AttributeError, TypeError):
            continue
        if cid:
            ids.add(cid)
    return ids


def new_card_id(db: sqlite3.Connection, taken: set[str] | None = None) -> str:
    """`abs` and five letters and digits like absK3f9Q, different from every card of either source (case ignored).

    A `taken` set is used and added to, so a batch does the lookup once."""
    if taken is None:
        taken = taken_card_ids(db)
    lowered = {t.casefold() for t in taken}
    while True:
        candidate = ID_PREFIX + "".join(secrets.choice(ID_ALPHABET) for _ in range(5))
        if candidate.casefold() not in lowered:
            taken.add(candidate)
            return candidate


def migrate_card_ids(db: sqlite3.Connection) -> int:
    """One time, at startup: cards made before the `abs` prefix get a new displayed ID. The slug is the real key
    (nothing else stores abs_cards.card_id: the download queue and book details hold IDs of uploaded cards), so only
    the ID shown on the card changes. Safe to run again: cards already starting with `abs` are left alone."""
    rows = db.execute("SELECT slug, card_id FROM abs_cards ORDER BY created_at, slug").fetchall()
    old = [r for r in rows if not r["card_id"].casefold().startswith(ID_PREFIX)]
    if not old:
        return 0
    taken = taken_card_ids(db)
    for r in old:
        db.execute("UPDATE abs_cards SET card_id = ? WHERE slug = ?", (new_card_id(db, taken), r["slug"]))
    db.commit()
    return len(old)


def _tidy_file_title(name: str) -> str:
    name = re.sub(r"\.[A-Za-z0-9]{2,4}$", "", name.strip())
    return " ".join(name.replace("_", " ").split())


def build_tracks(item: dict[str, Any], title: str | None = None) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """(playable tracks, chapter marks) from a fetched item. See the module note for the rules."""
    files = item["tracks"]
    chapters = [{"title": c["title"], "start": c["start"], "end": c["end"]} for c in item["chapters"]]
    tracks = []
    for f in files:
        if not f.get("ino"):
            continue
        tracks.append(
            {
                "title": _tidy_file_title(f["title"]),
                "start": 0.0,
                "duration": float(f.get("duration") or 0),
                "ino": f["ino"],
                "mimeType": f.get("mimeType") or "",
                "size": int(f.get("size") or 0),
            }
        )
    if not tracks:
        raise AbsError("That book has no audio files")
    if len(tracks) == 1:
        tracks[0]["title"] = title or item["title"]
        if not tracks[0]["duration"]:
            tracks[0]["duration"] = float(item.get("duration") or 0)
    elif len(chapters) == len(tracks):
        for t, c in zip(tracks, chapters):
            t["title"] = c["title"]
    return tracks, chapters


def preview_tracks(item: dict[str, Any], title: str | None = None) -> list[dict[str, Any]]:
    """The tracks a card made from this fetched book would show, numbered as the track title and icon routes
    number them (one per chapter for a one-file book, else one per file)."""
    tracks, chapters = build_tracks(item, title or _values(item)["title"])
    shown = chapterize(
        {
            "tracks": [{"num": i + 1, "title": t["title"] or f"Track {i + 1}", "duration": float(t["duration"] or 0)} for i, t in enumerate(tracks)],
            "chapters": chapters,
        }
    )["tracks"]
    # The number icon each track shows until another is chosen (the review screen).
    return [
        {"num": t["num"], "title": t["title"], "duration": float(t["duration"] or 0), "iconUrl": icon_url(i) if (i := number_icon_id(t["num"])) else None}
        for t in shown
    ]


async def _fetch_cover(source: sqlite3.Row, item_id: str) -> bytes | None:
    """The cover picture as Audiobookshelf has it, or None when there is no usable one."""
    try:
        _kind, stream = await remote.open_cover(source["base_url"], source["api_key"], item_id)
        return b"".join([chunk async for chunk in stream])
    except Exception as exc:  # an unreachable server or a hostile picture must not stop the card from being made
        print(f"[warn] No card art for Audiobookshelf item {item_id}: {type(exc).__name__}")
        return None


async def _cover_card_art(source: sqlite3.Row, item_id: str) -> tuple[bytes | None, int | None]:
    """(the card picture for a book, art_needs_fix of its source cover). (None, None) when Audiobookshelf has no usable cover."""
    data = await _fetch_cover(source, item_id)
    if data is None:
        return None, None
    try:
        art = await asyncio.to_thread(compose_card_art, data)
    except Exception as exc:
        print(f"[warn] No card art for Audiobookshelf item {item_id}: {type(exc).__name__}")
        return None, None
    wrong = needs_card_shape_fix(data)
    return art, None if wrong is None else int(wrong)


def _write_cover(slug: str, art: bytes | None, previous: str | None) -> str | None:
    folder = CACHE_DIR / slug
    if art is None:
        return previous
    folder.mkdir(parents=True, exist_ok=True)
    name = f"cover-{int(time.time())}-{secrets.token_hex(2)}.jpg"
    dest = folder / name
    dest.write_bytes(art)
    if previous and previous != name:
        (folder / previous).unlink(missing_ok=True)
    from .thumbnails import ensure_thumb

    ensure_thumb("card", slug, dest)
    return name


def _clean(overrides: dict[str, Any] | None) -> dict[str, str]:
    out = {}
    for key in OVERRIDABLE:
        value = (overrides or {}).get(key)
        if isinstance(value, str) and value.strip():
            out[key] = value.strip()
    return out


def _values(item: dict[str, Any]) -> dict[str, str]:
    return {
        "title": item["title"],
        "author": ", ".join(item["authors"]),
        "description": item["description"],
        "category": item["genres"][0] if item["genres"] else "",
        "age": "",
        "language": item["language"],
    }


async def create_abs_card(
    db: sqlite3.Connection, source_id: str, item_id: str, overrides: dict[str, Any] | None = None, taken: set[str] | None = None,
    auto_share: bool = True,
) -> str:
    """Makes a card from an Audiobookshelf book and returns its slug. `overrides` may set title, author,
    description, category, age (and language); those survive a refresh. Raises CardExists or AbsError.
    A bulk import passes the same `taken` set (see taken_card_ids) to every call, and auto_share=False because it
    shares each card with exactly the households the admin chose."""
    source = sources.get(db, source_id)
    if not source:
        raise AbsError("Audiobookshelf server not found")
    existing = sources.linked(db, source_id).get(item_id)
    if existing:
        raise CardExists(existing)
    item = await remote.get_item(source["base_url"], source["api_key"], item_id)
    chosen = _clean(overrides)
    values = {**_values(item), **chosen}
    tracks, chapters = build_tracks(item, values["title"])
    art, art_flag = await _cover_card_art(source, item_id)

    slug = f"abs-{uuid.uuid4().hex[:12]}"
    now = time.time()
    for _attempt in range(10):
        card_id = new_card_id(db, taken)
        try:
            db.execute(
                """
                INSERT INTO abs_cards (slug, card_id, source_id, item_id, title, author, description, category, age, language,
                                       tracks, chapters, duration, cover_path, overrides, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
                """,
                (
                    slug, card_id, source_id, item_id, values["title"], values["author"], values["description"],
                    values["category"], values["age"], values["language"], json.dumps(tracks), json.dumps(chapters),
                    sum(t["duration"] for t in tracks), json.dumps(sorted(chosen)), now, now,
                ),
            )
            db.execute("INSERT INTO abs_card_links (source_id, item_id, card_slug) VALUES (?, ?, ?)", (source_id, item_id, slug))
            break
        except sqlite3.IntegrityError as exc:
            db.rollback()
            if "card_id" in str(exc):  # another card took this id in the meantime: pick a new one
                continue
            raise CardExists(sources.linked(db, source_id).get(item_id, "")) from None
    else:
        raise AbsError("Couldn't find a free card ID")
    db.commit()
    # After the row exists, so a library scan keeps the folder.
    cover = _write_cover(slug, art, None)
    if cover:
        db.execute("UPDATE abs_cards SET cover_path = ?, art_needs_fix = ? WHERE slug = ?", (cover, art_flag, slug))
        db.commit()
    if auto_share:
        from .sharing import auto_share as share_automatically

        share_automatically(db, [slug])
    db.commit()
    abs_audio_hashes.wake()
    loudness.wake()
    return slug


def edit_abs_card(db: sqlite3.Connection, slug: str, changes: dict[str, str]) -> None:
    """Saves hand edits to the columns and marks them in `overrides`, so a refresh from Audiobookshelf keeps
    them (an emptied field stays empty). The title can't be emptied: the caller checks."""
    row = get_row(db, slug)
    if not row:
        raise KeyError(slug)
    changes = {k: v for k, v in changes.items() if k in OVERRIDABLE}
    if not changes:
        return
    kept = set(json.loads(row["overrides"] or "[]")) | set(changes)
    sets = ", ".join(f"{k} = ?" for k in changes)
    db.execute(
        f"UPDATE abs_cards SET {sets}, overrides = ?, updated_at = ? WHERE slug = ?",
        (*changes.values(), json.dumps(sorted(kept)), time.time(), slug),
    )
    db.commit()


def _file_marks(tracks: list[dict[str, Any]], chapters: list[dict[str, Any]], custom: bool) -> list[dict[str, Any]]:
    """The chapter tracks of a one-file book in the order shown; [] for any other layout."""
    return chapter_marks({"tracks": tracks, "chapters": chapters, "customOrder": custom})


def _follow_files(
    chapters: list[dict[str, Any]], lengths: list[float], order: list[int]
) -> list[dict[str, Any]]:
    """A several-file book's chapter marks (times over the whole book) once its files, `lengths` long, are in `order`
    (old indexes): each mark stays with its file."""
    starts: dict[int, float] = {}
    at = 0.0
    for i in order:
        starts[i] = at
        at += lengths[i]
    out = []
    for c in chapters:
        into = float(c.get("start") or 0)
        index = 0
        while index < len(lengths) - 1 and into >= lengths[index] - 0.001:
            into -= lengths[index]
            index += 1
        if index not in starts:
            continue
        span = float(c.get("end") or 0) - float(c.get("start") or 0)
        start = starts[index] + into
        out.append({**c, "start": round(start, 3), "end": round(min(start + span, starts[index] + lengths[index]), 3)})
    return sorted(out, key=lambda c: c["start"])


def _move_by_number(db: sqlite3.Connection, slug: str, moved: dict[int, int]) -> None:
    """Renamed titles and icons chosen over a card's own follow their displayed track."""
    for column in ("track_titles", "track_icons"):
        row = db.execute(f"SELECT {column} FROM card_overrides WHERE slug = ?", (slug,)).fetchone()
        if row and row[column]:
            kept = {str(moved[int(n)]): v for n, v in json.loads(row[column]).items() if int(n) in moved}
            db.execute(f"UPDATE card_overrides SET {column} = ? WHERE slug = ?", (json.dumps(kept) if kept else None, slug))


def _moved_icons(row: sqlite3.Row, moved: dict[int, int]) -> str:
    return json.dumps({str(moved[n]): i for n, i in track_icon_ids(row).items() if n in moved})


def reorder_abs_card(db: sqlite3.Connection, slug: str, order: list[int]) -> None:
    """Puts the displayed tracks in `order` (every old number once). The caller has checked it."""
    from .card_refresh import _move_marks

    row = get_row(db, slug)
    if not row:
        raise KeyError(slug)
    tracks = json.loads(row["tracks"] or "[]")
    chapters = json.loads(row["chapters"] or "[]")
    marks = _file_marks(tracks, chapters, bool(row["custom_order"]))
    moved = {old: new for new, old in enumerate(order, 1)}
    if marks:  # one file: only the chapter list turns; saved places and bookmarks are times in the file
        chapters = [marks[n - 1] for n in order]
        custom = chapters != sorted(chapters, key=lambda c: c["start"])
        _move_by_number(db, slug, moved)
    else:
        lengths = [float(t.get("duration") or 0) for t in tracks]
        indexes = [n - 1 for n in order]
        chapters = _follow_files(chapters, lengths, indexes)
        _move_marks(
            db, slug, [str(i) for i in range(len(tracks))], [str(i) for i in indexes], lengths, [lengths[i] for i in indexes]
        )
        tracks = [tracks[i] for i in indexes]
        custom = True
    now = time.time()
    db.execute(
        "UPDATE abs_cards SET tracks = ?, chapters = ?, track_icons = ?, custom_order = ?, tracks_changed_at = ?, "
        "updated_at = ? WHERE slug = ?",
        (json.dumps(tracks), json.dumps(chapters), _moved_icons(row, moved), int(custom), now, now, slug),
    )
    db.commit()


def _in_saved_order(saved: list[Any], fresh: list[Any], same: Any) -> list[tuple[int | None, int]]:
    """(index in `saved` or None, index in `fresh`) in the saved order: what is new goes after the one it follows in the
    source, what is gone drops."""
    left = list(range(len(fresh)))
    out: list[tuple[int | None, int]] = []
    for i, old in enumerate(saved):
        j = next((j for j in left if same(old, fresh[j])), None)
        if j is not None:
            left.remove(j)
            out.append((i, j))
    for j in left:
        at = next((n + 1 for n, (_i, k) in enumerate(out) if k == j - 1), 0)
        out.insert(at, (None, j))
    return out


def _keep_order(
    db: sqlite3.Connection, row: sqlite3.Row, tracks: list[dict[str, Any]], chapters: list[dict[str, Any]]
) -> tuple[list[dict[str, Any]], list[dict[str, Any]], str, bool, bool] | None:
    """The fresh book in a rearranged card's order: (tracks, chapters, track icons, still rearranged, set changed).
    None when the layout is another one altogether (one file became several, say)."""
    from .card_refresh import _move_marks

    old_tracks = json.loads(row["tracks"] or "[]")
    old_marks = _file_marks(old_tracks, json.loads(row["chapters"] or "[]"), True)
    if old_marks:
        marks = _file_marks(tracks, chapters, False)
        if not marks:
            return None
        pairs = _in_saved_order(
            old_marks, marks,
            lambda a, b: abs(a["start"] - b["start"]) <= 0.05 and abs(a["end"] - b["end"]) <= 0.05,
        )
        moved = {i + 1: n for n, (i, _j) in enumerate(pairs, 1) if i is not None}
        changed = len(moved) != len(old_marks) or len(moved) != len(pairs)
        if changed:
            _move_by_number(db, row["slug"], moved)
        return tracks, [marks[j] for _i, j in pairs], _moved_icons(row, moved), True, changed
    if len(old_tracks) < 2 or len(tracks) < 2:
        return None
    pairs = _in_saved_order(old_tracks, tracks, lambda a, b: a["ino"] == b["ino"])
    order = [j for _i, j in pairs]
    lengths = [float(t.get("duration") or 0) for t in tracks]
    moved = {i + 1: n for n, (i, _j) in enumerate(pairs, 1) if i is not None}
    changed = len(moved) != len(old_tracks) or len(moved) != len(pairs)
    if changed:
        _move_marks(
            db, row["slug"], [t["ino"] for t in old_tracks], [tracks[j]["ino"] for j in order],
            [float(t.get("duration") or 0) for t in old_tracks], [lengths[j] for j in order],
        )
    return [tracks[j] for j in order], _follow_files(chapters, lengths, order), _moved_icons(row, moved), True, changed


async def refresh_abs_card(db: sqlite3.Connection, slug: str) -> None:
    """Pulls metadata, chapters and cover again. Anything the admin set by hand stays."""
    row = get_row(db, slug)
    if not row:
        raise KeyError(slug)
    source = sources.get(db, row["source_id"])
    if not source:
        raise AbsError("Audiobookshelf server not found")
    item = await remote.get_item(source["base_url"], source["api_key"], row["item_id"])
    kept = set(json.loads(row["overrides"] or "[]"))
    fresh = _values(item)
    values = {k: (row[k] if k in kept else fresh[k]) for k in OVERRIDABLE}
    tracks, chapters = build_tracks(item, values["title"])
    # A picture chosen by hand stays; only an automatic one is fetched again.
    # A failed fetch keeps the previous picture and its flag.
    flag = row["art_needs_fix"]
    if row["cover_custom"]:
        cover = row["cover_path"]
    else:
        art, fetched = await _cover_card_art(source, row["item_id"])
        cover = _write_cover(slug, art, row["cover_path"])
        if art is not None:
            flag = fetched
    # The age range is never on the remote side.
    values["age"] = row["age"]
    # Chosen track icons stay while the displayed tracks are the same ones: a different count means a different layout.
    same = displayed_count(tracks, chapters) == displayed_count(json.loads(row["tracks"] or "[]"), json.loads(row["chapters"] or "[]"))
    icons = row["track_icons"] if same else "{}"
    custom = False
    changed_at = row["tracks_changed_at"]
    if row["custom_order"]:
        row = get_row(db, slug)  # the fetches above may have let another change in
        kept_order = _keep_order(db, row, tracks, chapters)
        if kept_order:
            tracks, chapters, icons, custom, set_changed = kept_order
            changed_at = time.time() if set_changed else row["tracks_changed_at"]
        else:
            changed_at = time.time()
    db.execute(
        """
        UPDATE abs_cards SET title = ?, author = ?, description = ?, category = ?, age = ?, language = ?,
            tracks = ?, chapters = ?, duration = ?, cover_path = ?, art_needs_fix = ?, track_icons = ?, custom_order = ?, tracks_changed_at = ?,
            updated_at = ? WHERE slug = ?
        """,
        (
            values["title"], values["author"], values["description"], values["category"], values["age"],
            values["language"], json.dumps(tracks), json.dumps(chapters), sum(t["duration"] for t in tracks),
            cover, flag, icons, int(custom), changed_at, time.time(), slug,
        ),
    )
    # Checksums of files that are gone from the book go; the new or changed ones are worked out.
    abs_audio_hashes.forget(db, row["source_id"], row["item_id"], {t["ino"] for t in tracks})
    db.commit()
    abs_audio_hashes.wake()
    loudness.wake()


def art_flag(db: sqlite3.Connection, slug: str) -> bool | None:
    """The hidden art_needs_fix flag (True, False, or None when not checked or not an Audiobookshelf card)."""
    row = get_row(db, slug)
    return None if not row or row["art_needs_fix"] is None else bool(row["art_needs_fix"])


def set_custom_art(db: sqlite3.Connection, slug: str, art: bytes, needs_fix: bool = False) -> None:
    """Uses this card picture (JPEG bytes from compose_upload_art) instead of the automatic one, until reset.
    `needs_fix` is whether the uploaded picture was not card-shaped (see artwork.needs_card_shape_fix)."""
    row = get_row(db, slug)
    if not row:
        raise KeyError(slug)
    cover = _write_cover(slug, art, row["cover_path"])
    db.execute("UPDATE abs_cards SET cover_path = ?, cover_custom = 1, art_needs_fix = ?, updated_at = ? WHERE slug = ?", (cover, int(needs_fix), time.time(), slug))
    db.commit()


async def reset_art(db: sqlite3.Connection, slug: str) -> None:
    """Back to the automatic picture: fetched from Audiobookshelf again. Without a reachable, usable cover the card
    has no picture (the hand-picked one is gone either way)."""
    row = get_row(db, slug)
    if not row:
        raise KeyError(slug)
    art, flag = None, None
    source = sources.get(db, row["source_id"])
    if source:
        art, flag = await _cover_card_art(source, row["item_id"])
    previous = row["cover_path"]
    cover = _write_cover(slug, art, previous) if art is not None else None
    if art is None and previous:
        (CACHE_DIR / slug / previous).unlink(missing_ok=True)
    if cover is None:
        from .thumbnails import delete_thumb

        delete_thumb("card", slug)
    db.execute("UPDATE abs_cards SET cover_path = ?, cover_custom = 0, art_needs_fix = ?, updated_at = ? WHERE slug = ?", (cover, flag, time.time(), slug))
    db.commit()


BACKFILL_AT_ONCE = 3


async def backfill_art_flags() -> None:
    """Checks the cards made before the flag existed: fetches each automatic cover again and stores only the flag, never
    the picture. A few at a time. An unreachable server leaves NULL for next time; a flag set meanwhile is not overwritten.
    Never raises (it runs in the background)."""
    try:
        with get_db() as db:
            rows = db.execute(
                "SELECT slug, source_id, item_id, cover_path FROM abs_cards WHERE art_needs_fix IS NULL AND cover_custom = 0 AND cover_path IS NOT NULL"
            ).fetchall()
            found = {r["slug"]: (r, sources.get(db, r["source_id"])) for r in rows}
        gate = asyncio.Semaphore(BACKFILL_AT_ONCE)

        async def check(row: sqlite3.Row, source: sqlite3.Row | None) -> None:
            if not source:
                return
            async with gate:
                data = await _fetch_cover(source, row["item_id"])
            wrong = needs_card_shape_fix(data) if data else None
            if wrong is None:
                return
            with get_db() as db:
                db.execute(
                    "UPDATE abs_cards SET art_needs_fix = ? WHERE slug = ? AND art_needs_fix IS NULL AND cover_path = ?",
                    (int(wrong), row["slug"], row["cover_path"]),
                )

        await asyncio.gather(*(check(r, s) for r, s in found.values()), return_exceptions=True)
    except Exception as exc:
        print(f"[warn] Could not check card art shapes: {type(exc).__name__}")
    await repair_cut_descriptions()


OLD_CUT_LIMIT = 200


def _old_cut_python(text: str) -> str:
    """What the review screen's server-side shortening made of a description (it used to cut at 200 characters)."""
    text = " ".join((text or "").split())
    if len(text) <= OLD_CUT_LIMIT:
        return text
    cut = text[:OLD_CUT_LIMIT].rsplit(" ", 1)[0].rstrip(",;:- ")
    return (cut or text[:OLD_CUT_LIMIT]) + "…"


def _old_cut_web(text: str) -> str:
    """The same cut as the web form made it (shortText)."""
    plain = " ".join((text or "").split())
    if len(plain) <= OLD_CUT_LIMIT:
        return plain
    cut = re.sub(r"[,;:\- ]+$", "", re.sub(r"\s+\S*$", "", plain[:OLD_CUT_LIMIT]))
    return (cut or plain[:OLD_CUT_LIMIT]) + "…"


async def repair_cut_descriptions() -> None:
    """Cards made from a description the review screen had cut to 200 characters (saved as a hand edit): when the
    stored text ends with "…", `description` is in the overrides and the text equals what the old cut makes of the
    description Audiobookshelf has now, store the full text and drop `description` from the overrides. Anything else is
    a real edit and is left alone. An unreachable server leaves the card for next time. Never raises."""
    try:
        with get_db() as db:
            rows = [
                r
                for r in db.execute("SELECT slug, source_id, item_id, description, overrides FROM abs_cards WHERE description LIKE '%…'").fetchall()
                if "description" in json.loads(r["overrides"] or "[]")
            ]
            found = [(r, sources.get(db, r["source_id"])) for r in rows]
        gate = asyncio.Semaphore(BACKFILL_AT_ONCE)

        async def repair(row: sqlite3.Row, source: sqlite3.Row | None) -> None:
            if not source:
                return
            async with gate:
                full = (await remote.get_item(source["base_url"], source["api_key"], row["item_id"]))["description"]
            if not full or row["description"] not in {_old_cut_python(full), _old_cut_web(full)}:
                return
            with get_db() as db:
                latest = db.execute("SELECT overrides FROM abs_cards WHERE slug = ?", (row["slug"],)).fetchone()
                kept = [k for k in json.loads(latest["overrides"] or "[]") if k != "description"] if latest else []
                db.execute(
                    "UPDATE abs_cards SET description = ?, overrides = ? WHERE slug = ? AND description = ?",
                    (full, json.dumps(kept), row["slug"], row["description"]),
                )

        await asyncio.gather(*(repair(r, s) for r, s in found), return_exceptions=True)
    except Exception as exc:
        print(f"[warn] Could not repair cut descriptions: {type(exc).__name__}")


def set_track_icon(db: sqlite3.Connection, slug: str, num: int, icon_id: str | None) -> None:
    """Sets (or with None clears) the icon of track `num`. Raises KeyError for an unknown card, IndexError for a track."""
    row = get_row(db, slug)
    if not row:
        raise KeyError(slug)
    if not 1 <= num <= displayed_count(json.loads(row["tracks"] or "[]"), json.loads(row["chapters"] or "[]")):
        raise IndexError(num)
    icons = {str(k): v for k, v in track_icon_ids(row).items()}
    if icon_id:
        icons[str(num)] = icon_id
    else:
        icons.pop(str(num), None)
    db.execute("UPDATE abs_cards SET track_icons = ?, updated_at = ? WHERE slug = ?", (json.dumps(icons), time.time(), slug))
    db.commit()


def track_icon_bytes(db: sqlite3.Connection, slug: str, num: int) -> bytes | None:
    """PNG bytes of the icon for displayed track `num` (the numbering of chapter tracks when the card is split into
    them): the chosen one, else the number icon. None above 100 with none chosen, or when the card is not an
    Audiobookshelf card."""
    row = get_row(db, slug)
    if not row:
        return None
    icon_id = track_icon_ids(row).get(num)
    path = icon_path(icon_id) if icon_id else None
    return path.read_bytes() if path else number_icon_bytes(num)


# Everything keyed by a card's slug that a removed card must not leave behind.
_SLUG_TABLES = (
    ("household_card_shares", "card_slug"),
    ("collection_cards", "card_slug"),
    ("card_first_seen", "card_slug"),
    ("household_approvals", "card_slug"),
    ("nfc_card_links", "slug"),
    ("child_shelf", "card_slug"),
    ("card_approvals", "card_slug"),
    ("up_next", "card_slug"),
    ("active_streams", "card_slug"),
    ("playback_progress", "card_slug"),
    ("abs_bookmarks", "card_slug"),
    ("abs_playlist_items", "card_slug"),
    ("abs_card_links", "card_slug"),
    ("device_saved_books", "card_slug"),
    ("card_overrides", "slug"),
    ("audio_loudness", "slug"),
)


def delete_abs_card(db: sqlite3.Connection, slug: str) -> bool:
    row = get_row(db, slug)
    if not row:
        return False
    for table, column in _SLUG_TABLES:
        try:
            db.execute(f"DELETE FROM {table} WHERE {column} = ?", (slug,))
        except sqlite3.OperationalError:
            pass  # a table this install never made
    db.execute("DELETE FROM abs_cards WHERE slug = ?", (slug,))
    abs_audio_hashes.forget(db, row["source_id"], row["item_id"])
    db.commit()
    shutil.rmtree(CACHE_DIR / slug, ignore_errors=True)
    return True


# ---------------------------------------------------------------------------
# Playing
# ---------------------------------------------------------------------------


def _audio_type(upstream: str, stored: str, ino_name: str) -> str:
    kind = (upstream or "").split(";")[0].strip().lower()
    # Never pass on what an unexpected server says (such as text/html): only audio types go to the client.
    if kind.startswith("audio/"):
        return kind
    if stored.startswith("audio/"):
        return stored
    return AUDIO_EXTRA_TYPES.get(ino_name, "audio/mpeg")


def proxy_track(slug: str, track_num: int, range_header: str | None) -> tuple[dict[str, Any], dict[str, Any], Response] | None:
    """(card, track, response) streaming one track from Audiobookshelf, or None when `slug` is not one of
    these cards. The caller has already applied the household, child and daily-limit rules.

    Range requests pass through (206 and Content-Range included); nothing redirects, and the key never leaves.
    """
    with get_db() as db:
        row = get_row(db, slug)
        if not row:
            return None
        source = sources.get(db, row["source_id"])
    card = card_dict(row)
    stored = json.loads(row["tracks"] or "[]")
    if not source or not 1 <= track_num <= len(stored):
        raise HTTPException(status_code=404, detail="Audio track not found")
    track = card["tracks"][track_num - 1]
    try:
        client, res = remote.open_file(source["base_url"], source["api_key"], row["item_id"], stored[track_num - 1]["ino"], range_header)
    except AbsError:
        raise HTTPException(status_code=502, detail="The audio server could not be reached") from None

    def close() -> None:
        res.close()
        client.close()

    if res.status_code not in (200, 206, 416):
        close()
        if res.status_code == 404:
            raise HTTPException(status_code=404, detail="Audio track not found")
        raise HTTPException(status_code=502, detail="The audio server did not answer")

    headers = {k.title(): v for k, v in res.headers.items() if k.lower() in remote.FORWARDED_HEADERS and k.lower() != "content-type"}
    headers["Accept-Ranges"] = "bytes"
    headers["X-Content-Type-Options"] = "nosniff"
    media_type = _audio_type(res.headers.get("content-type", ""), stored[track_num - 1].get("mimeType") or "", Path(track["audioFileName"]).suffix.lower())

    if res.status_code == 416:
        close()
        return card, track, Response(status_code=416, headers=headers)

    def body():
        try:
            for chunk in res.iter_raw(65536):
                yield chunk
        except httpx.HTTPError:
            pass  # the connection to the audio server dropped; the player will ask again
        finally:
            close()

    return card, track, StreamingResponse(body(), status_code=res.status_code, headers=headers, media_type=media_type, background=BackgroundTask(close))
