"""Automatic collections merged with the admin's stored edits."""

from __future__ import annotations

import re
import secrets
import sqlite3
import time
from pathlib import Path
from typing import Any

from . import db as dbmod
from .collections import collections_by_slug

AUTO_PREFIX = "auto:"
ART_NAME = re.compile(r"c\d+-[0-9a-f]{8}\.jpg")


def art_dir() -> Path:
    return dbmod.DATA_DIR / "collection_art"


def art_url(name: str | None) -> str | None:
    return f"/api/collection-art/{name}" if name else None


def art_path(name: str) -> Path | None:
    return art_dir() / name if ART_NAME.fullmatch(name or "") and (art_dir() / name).is_file() else None


def set_art(db: sqlite3.Connection, row_id: int, jpeg: bytes) -> str:
    """Stores picture bytes as this collection's art (a new file name each time, so browsers never show a stale one)
    and returns the file name. The previous picture is removed."""
    old = db.execute("SELECT art FROM collections WHERE id = ?", (row_id,)).fetchone()
    name = f"c{row_id}-{secrets.token_hex(4)}.jpg"
    art_dir().mkdir(parents=True, exist_ok=True)
    (art_dir() / name).write_bytes(jpeg)
    db.execute("UPDATE collections SET art = ?, updated_at = ? WHERE id = ?", (name, time.time(), row_id))
    if old and old["art"]:
        (art_dir() / old["art"]).unlink(missing_ok=True)
    from .thumbnails import ensure_thumb

    ensure_thumb("col", str(row_id), art_dir() / name)
    return name


def clear_art(db: sqlite3.Connection, row_id: int) -> None:
    old = db.execute("SELECT art FROM collections WHERE id = ?", (row_id,)).fetchone()
    db.execute("UPDATE collections SET art = NULL, updated_at = ? WHERE id = ?", (time.time(), row_id))
    if old and old["art"]:
        (art_dir() / old["art"]).unlink(missing_ok=True)
    from .thumbnails import delete_thumb

    delete_thumb("col", str(row_id))


def cover_urls(db: sqlite3.Connection, names: set[str]) -> dict[str, str]:
    """Collection name -> custom art URL, only for `names` (the collections this person sees)."""
    rows = db.execute("SELECT name, art FROM collections WHERE art IS NOT NULL AND hidden = 0")
    return {r["name"]: art_url(r["art"]) for r in rows if r["name"] in names}


def thumb_urls(db: sqlite3.Connection, names: set[str]) -> dict[str, str]:
    """Collection name -> thumbnail URL, only for `names` (the collections this person sees)."""
    from .thumbnails import collection_thumb_url

    out: dict[str, str] = {}
    for r in db.execute("SELECT id, name, art FROM collections WHERE art IS NOT NULL AND hidden = 0"):
        if r["name"] not in names:
            continue
        url = collection_thumb_url(r["id"], r["art"])
        if url:
            out[r["name"]] = url
    return out


def auto_groups(cards: list[dict[str, Any]]) -> dict[str, list[str]]:
    """Map each automatic collection name to its slugs, in library order."""
    groups: dict[str, list[str]] = {}
    for slug, names in collections_by_slug(cards).items():
        for name in names:
            groups.setdefault(name, []).append(slug)
    return groups


def _stored(db: sqlite3.Connection) -> list[dict[str, Any]]:
    rows = [dict(r) for r in db.execute("SELECT * FROM collections ORDER BY name COLLATE NOCASE")]
    members: dict[int, list[str]] = {}
    for r in db.execute("SELECT collection_id, card_slug FROM collection_cards ORDER BY position, added_at"):
        members.setdefault(r["collection_id"], []).append(r["card_slug"])
    for r in rows:
        r["slugs"] = members.get(r["id"], [])
    return rows


def all_collections(db: sqlite3.Connection, cards: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Every collection: {key, name, source, hidden, slugs, art} (art: the file name of a custom picture, or None)."""
    known = {c["slug"] for c in cards}
    stored = _stored(db)
    claimed = set()
    for r in stored:
        claimed.add(r["name"].casefold())
        if r["auto_name"]:
            claimed.add(r["auto_name"].casefold())
    out = [
        {"key": AUTO_PREFIX + name, "name": name, "source": "auto", "hidden": False, "slugs": slugs, "art": None}
        for name, slugs in auto_groups(cards).items()
        if name.casefold() not in claimed
    ]
    for r in stored:
        out.append({
            "key": str(r["id"]),
            "name": r["name"],
            "source": r["source"],
            "hidden": bool(r["hidden"]),
            "slugs": [s for s in r["slugs"] if s in known],
            "art": r.get("art"),
        })
    out.sort(key=lambda c: c["name"].casefold())
    return out


def final_by_slug(db: sqlite3.Connection, cards: list[dict[str, Any]]) -> dict[str, list[str]]:
    """What /api/library serves: visible collection names per slug."""
    out: dict[str, list[str]] = {}
    for col in all_collections(db, cards):
        if not col["hidden"]:
            for slug in col["slugs"]:
                out.setdefault(slug, []).append(col["name"])
    return out


def find(db: sqlite3.Connection, cards: list[dict[str, Any]], key: str) -> dict[str, Any] | None:
    return next((c for c in all_collections(db, cards) if c["key"] == key), None)


def can_see(user: dict[str, Any], key: str) -> bool:
    """The same rule as the library: a collection shows when it is not hidden and holds a book this person may see.
    A server admin sees every one (the admin collections list shows them)."""
    if user.get("server_admin"):
        return True
    from .archives import build_library
    from .parental import CardFilter

    # A child's session a parent has unlocked can browse the household's whole library, so its pictures too.
    flt = CardFilter(user, all_access=True)
    cards = flt.apply(build_library())
    with dbmod.get_db() as db:
        col = find(db, cards, key)
    return bool(col and not col["hidden"] and (col["slugs"] or not flt.active))


def set_slugs(db: sqlite3.Connection, row_id: int, slugs: list[str]) -> None:
    now = time.time()
    db.execute("DELETE FROM collection_cards WHERE collection_id = ?", (row_id,))
    db.executemany(
        "INSERT INTO collection_cards (collection_id, card_slug, position, added_at) VALUES (?, ?, ?, ?)",
        [(row_id, s, i, now) for i, s in enumerate(dict.fromkeys(slugs))],
    )
    db.execute("UPDATE collections SET updated_at = ? WHERE id = ?", (now, row_id))


def create(db: sqlite3.Connection, name: str, slugs: list[str], source: str = "manual", auto_name: str | None = None, hidden: bool = False) -> int:
    now = time.time()
    cur = db.execute(
        "INSERT INTO collections (name, source, hidden, auto_name, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
        (name, source, int(hidden), auto_name, now, now),
    )
    set_slugs(db, cur.lastrowid, slugs)
    return cur.lastrowid


def materialize(db: sqlite3.Connection, col: dict[str, Any]) -> int:
    """Return the row id for a collection, storing an automatic one as an override first."""
    if col["source"] != "auto":
        return int(col["key"])
    row_id = create(db, col["name"], col["slugs"], source="auto_override", auto_name=col["name"])
    # Households the automatic collection was shared with keep it under its stored key.
    db.execute("UPDATE OR IGNORE household_collection_shares SET collection_key = ? WHERE collection_key = ?", (str(row_id), col["key"]))
    db.execute("DELETE FROM household_collection_shares WHERE collection_key = ?", (col["key"],))
    return row_id


def name_taken(db: sqlite3.Connection, cards: list[dict[str, Any]], name: str, except_key: str | None = None) -> bool:
    folded = name.casefold()
    return any(c["name"].casefold() == folded and c["key"] != except_key for c in all_collections(db, cards))


def add_slugs(db: sqlite3.Connection, col: dict[str, Any], slugs: list[str]) -> int:
    """Only ever adds; keeps every current member."""
    row_id = materialize(db, col)
    current = col["slugs"]
    set_slugs(db, row_id, current + [s for s in slugs if s not in current])
    return row_id
