"""Admin edits to an uploaded card's details, kept apart from its archive so a rescan or re-upload keeps them.

Audiobookshelf cards use this table only for track titles (`track_titles`): their details and chosen track icons are columns of
abs_cards (see abs_cards.py). Archive cards keep their chosen icons here (`track_icons`).
`build_library` calls apply_overrides on the archive cards, so every list, search, filter, share and recap
sees the edited values.
"""
from __future__ import annotations

import json
import re
import secrets
import sqlite3
import time
from pathlib import Path
from typing import Any

from . import db as dbmod, icon_store
from .chapters import chapter_marks

# Edited field -> the key in a card's `card` block.
FIELD_KEYS = {
    "title": "Title",
    "author": "Author",
    "description": "Description",
    "category": "Category",
    "age": "AgeRange",
    "language": "Languages",
}


def init_card_overrides(db: sqlite3.Connection) -> None:
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS card_overrides (
            slug TEXT PRIMARY KEY,
            title TEXT,
            author TEXT,
            description TEXT,
            category TEXT,
            age TEXT,
            language TEXT,
            updated_at REAL NOT NULL
        );
        """
    )
    try:
        db.execute("ALTER TABLE card_overrides ADD COLUMN art TEXT")
    except sqlite3.OperationalError:  # column already there
        pass
    try:
        db.execute("ALTER TABLE card_overrides ADD COLUMN track_titles TEXT")
    except sqlite3.OperationalError:
        pass
    try:
        db.execute("ALTER TABLE card_overrides ADD COLUMN track_icons TEXT")
    except sqlite3.OperationalError:
        pass


ART_NAME = re.compile(r"[a-z0-9][a-z0-9._-]{0,120}-[0-9a-f]{8}\.jpg")


def art_dir() -> Path:
    return dbmod.DATA_DIR / "card_art"


def art_url(name: str | None) -> str | None:
    return f"/api/card-art/{name}" if name else None


def art_path(name: str) -> Path | None:
    return art_dir() / name if ART_NAME.fullmatch(name or "") and (art_dir() / name).is_file() else None


def _slug_part(slug: str) -> str:
    return re.sub(r"[^a-z0-9._-]+", "-", slug.lower()).strip("-.")[:80] or "card"


def _drop_if_empty(db: sqlite3.Connection, slug: str) -> None:
    """Removes the card's row when no edit of any kind is left in it."""
    empty = " AND ".join(f"{column} IS NULL" for column in (*FIELD_KEYS, "art", "track_titles", "track_icons"))
    db.execute(f"DELETE FROM card_overrides WHERE slug = ? AND {empty}", (slug,))


def set_art(db: sqlite3.Connection, slug: str, jpeg: bytes) -> str:
    """Stores picture bytes as this archive card's art (a new file name each time, so nothing shows a stale one)
    and returns the file name. The previous picture is removed."""
    old = db.execute("SELECT art FROM card_overrides WHERE slug = ?", (slug,)).fetchone()
    name = f"{_slug_part(slug)}-{secrets.token_hex(4)}.jpg"
    art_dir().mkdir(parents=True, exist_ok=True)
    (art_dir() / name).write_bytes(jpeg)
    if old:
        db.execute("UPDATE card_overrides SET art = ?, updated_at = ? WHERE slug = ?", (name, time.time(), slug))
    else:
        db.execute("INSERT INTO card_overrides (slug, art, updated_at) VALUES (?, ?, ?)", (slug, name, time.time()))
    db.commit()
    if old and old["art"]:
        (art_dir() / old["art"]).unlink(missing_ok=True)
    from .thumbnails import ensure_thumb

    ensure_thumb("card", slug, art_dir() / name)
    return name


def clear_art(db: sqlite3.Connection, slug: str) -> None:
    old = db.execute("SELECT * FROM card_overrides WHERE slug = ?", (slug,)).fetchone()
    if not old or not old["art"]:
        return
    db.execute("UPDATE card_overrides SET art = NULL, updated_at = ? WHERE slug = ?", (time.time(), slug))
    _drop_if_empty(db, slug)
    db.commit()
    (art_dir() / old["art"]).unlink(missing_ok=True)
    from .thumbnails import delete_thumb

    delete_thumb("card", slug)


def parse_by_track(raw: str | None) -> dict[int, str]:
    """A saved {track number: title or icon id} column."""
    try:
        data = json.loads(raw or "{}")
    except ValueError:
        return {}
    return {int(k): v for k, v in data.items() if str(k).isdigit() and isinstance(v, str) and v} if isinstance(data, dict) else {}


def load_overrides(db: sqlite3.Connection) -> dict[str, dict[str, Any]]:
    """slug -> only the fields that are set (plus `art`, the picture file name, when one is set)."""
    try:
        rows = db.execute("SELECT * FROM card_overrides").fetchall()
    except sqlite3.OperationalError:  # tables not made yet
        return {}
    out: dict[str, dict[str, Any]] = {}
    for r in rows:
        mine = {f: r[f] for f in FIELD_KEYS if r[f] is not None}
        if r["art"]:
            mine["art"] = r["art"]
        titles = parse_by_track(r["track_titles"])
        if titles:
            mine["trackTitles"] = titles  # type: ignore[assignment]
        icons = parse_by_track(r["track_icons"])
        if icons:
            mine["trackIcons"] = icons  # type: ignore[assignment]
        out[r["slug"]] = mine
    return out


def apply_overrides(cards: list[dict[str, Any]], db: sqlite3.Connection) -> list[dict[str, Any]]:
    """The cards with their edits laid over the archive's own details (new dicts: indexed cards are not changed)."""
    overrides = load_overrides(db)
    if not overrides:
        return cards
    out = []
    for card in cards:
        mine = overrides.get(card["slug"])
        if not mine:
            out.append(card)
            continue
        meta = dict(card.get("card") or {})
        extra: dict[str, Any] = {}
        for field, value in mine.items():
            if field == "art":
                extra["coverUrl"] = art_url(value)
            elif field == "trackTitles":
                extra["trackTitles"] = value
            elif field == "trackIcons":
                # Audiobookshelf cards keep their icons in abs_cards.
                if card.get("source") != "audiobookshelf":
                    extra["tracks"] = _with_icons(card.get("tracks") or [], value)
            else:
                meta[FIELD_KEYS[field]] = value
        if card.get("source") != "audiobookshelf" and _edits_show(card, mine):
            extra["hasEdits"] = True
        out.append({**card, "card": meta, **extra})
    return out


def _edits_show(card: dict[str, Any], mine: dict[str, Any]) -> bool:
    """Whether an archive card's edits change anything that is shown (`card` is the card without them)."""
    meta = card.get("card") or {}
    tracks = {int(t.get("num") or 0): t for t in card.get("tracks") or []}
    if any(mine[field] != (meta.get(key) or "") for field, key in FIELD_KEYS.items() if field in mine):
        return True
    if art_path(mine.get("art") or ""):
        return True
    if any(num in tracks and title != (tracks[num].get("title") or "") for num, title in mine.get("trackTitles", {}).items()):
        return True
    return any(num in tracks and icon_store.icon_path(icon) for num, icon in mine.get("trackIcons", {}).items())


def _with_icons(tracks: list[dict[str, Any]], icons: dict[int, str]) -> list[dict[str, Any]]:
    """The tracks with the chosen icons (new dicts for those; an icon whose file is gone leaves the card's own)."""
    out = []
    for t in tracks:
        icon = icons.get(int(t.get("num") or 0))
        if icon and icon_store.icon_path(icon):
            t = {**t, "iconUrl": icon_store.icon_url(icon), "iconChosen": True, "originalIconUrl": t.get("iconUrl")}
        out.append(t)
    return out


def set_overrides(db: sqlite3.Connection, slug: str, values: dict[str, str]) -> None:
    """`values` maps a field to its new text, or to "" to go back to the archive's own value."""
    row = db.execute("SELECT * FROM card_overrides WHERE slug = ?", (slug,)).fetchone()
    merged = {f: (row[f] if row else None) for f in FIELD_KEYS}
    for field, value in values.items():
        merged[field] = value or None
    columns = ", ".join(FIELD_KEYS)
    updates = ", ".join(f"{column} = excluded.{column}" for column in (*FIELD_KEYS, "updated_at"))
    # Only the detail columns are written: art, track titles and icons stay as they are.
    db.execute(
        f"""
        INSERT INTO card_overrides (slug, {columns}, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(slug) DO UPDATE SET {updates}
        """,
        (slug, *(merged[f] for f in FIELD_KEYS), time.time()),
    )
    _drop_if_empty(db, slug)
    db.commit()


def _set_by_track(db: sqlite3.Connection, slug: str, column: str, changes: dict[int, str | None]) -> None:
    """Merges {track number: value} into one saved column; an empty value removes that track's entry."""
    row = db.execute(f"SELECT {column} FROM card_overrides WHERE slug = ?", (slug,)).fetchone()
    values = parse_by_track(row[column]) if row else {}
    for num, value in changes.items():
        if value:
            values[num] = value
        else:
            values.pop(num, None)
    raw = json.dumps({str(k): v for k, v in sorted(values.items())}) if values else None
    if row:
        db.execute(f"UPDATE card_overrides SET {column} = ?, updated_at = ? WHERE slug = ?", (raw, time.time(), slug))
        _drop_if_empty(db, slug)
    elif raw:
        db.execute(f"INSERT INTO card_overrides (slug, {column}, updated_at) VALUES (?, ?, ?)", (slug, raw, time.time()))
    db.commit()


def set_track_titles(db: sqlite3.Connection, slug: str, changes: dict[int, str]) -> None:
    """Merges new track titles (displayed track number -> title) into the card's saved ones; "" resets a track."""
    _set_by_track(db, slug, "track_titles", changes)


def set_track_icon(db: sqlite3.Connection, slug: str, num: int, icon_id: str | None) -> None:
    """Sets (or with None clears) the chosen icon of an archive card's track."""
    _set_by_track(db, slug, "track_icons", {num: icon_id})


def apply_track_titles(card: dict[str, Any]) -> dict[str, Any]:
    """The card with its renamed tracks (a copy; the card itself when nothing is renamed). Call it after chapterize:
    titles are keyed by the displayed track number. A renamed track keeps its first title as `originalTitle`.

    A one-file book that is not split into chapter tracks shows one track, so the titles go on its chapter list."""
    titles: dict[int, str] = card.get("trackTitles") or {}
    if not titles:
        return card
    out = dict(card)
    marks = chapter_marks(card)
    if marks and not card.get("chapterTracks"):
        out["chapters"] = [{**m, "title": titles.get(i + 1, m["title"] or f"Chapter {i + 1}")} for i, m in enumerate(marks)]
        return out
    tracks = []
    for t in card.get("tracks") or []:
        new = titles.get(int(t.get("num") or 0))
        tracks.append({**t, "title": new, "originalTitle": t.get("title") or ""} if new else t)
    out["tracks"] = tracks
    return out
