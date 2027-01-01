"""Audiobookshelf servers Lantern can read from. The API key stays in this table and never leaves the server."""
from __future__ import annotations

import sqlite3
import time
import uuid
from typing import Any


def init_abs_sources(db: sqlite3.Connection) -> None:
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS abs_sources (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            base_url TEXT NOT NULL,
            api_key TEXT NOT NULL,
            created_at REAL NOT NULL,
            last_ok_at REAL,
            last_error TEXT
        );
        -- Which Audiobookshelf books already became cards. Filled when cards are made from them.
        CREATE TABLE IF NOT EXISTS abs_card_links (
            source_id TEXT NOT NULL REFERENCES abs_sources(id) ON DELETE CASCADE,
            item_id TEXT NOT NULL,
            card_slug TEXT NOT NULL,
            PRIMARY KEY (source_id, item_id)
        );
        """
    )


def public(row: sqlite3.Row) -> dict[str, Any]:
    """What the admin may see of a source: never the key itself."""
    return {
        "id": row["id"],
        "name": row["name"],
        "baseUrl": row["base_url"],
        "hasKey": bool(row["api_key"]),
        "createdAt": row["created_at"],
        "lastOkAt": row["last_ok_at"],
        "lastError": row["last_error"],
    }


def get(db: sqlite3.Connection, source_id: str) -> sqlite3.Row | None:
    return db.execute("SELECT * FROM abs_sources WHERE id = ?", (source_id,)).fetchone()


def all_rows(db: sqlite3.Connection) -> list[sqlite3.Row]:
    return db.execute("SELECT * FROM abs_sources ORDER BY created_at, rowid").fetchall()


def create(db: sqlite3.Connection, name: str, base_url: str, api_key: str) -> sqlite3.Row:
    source_id = f"abs-{uuid.uuid4().hex[:10]}"
    db.execute(
        "INSERT INTO abs_sources (id, name, base_url, api_key, created_at) VALUES (?, ?, ?, ?, ?)",
        (source_id, name, base_url, api_key, time.time()),
    )
    return get(db, source_id)  # type: ignore[return-value]


def record_result(db: sqlite3.Connection, source_id: str, error: str | None) -> None:
    if error is None:
        db.execute("UPDATE abs_sources SET last_ok_at = ?, last_error = NULL WHERE id = ?", (time.time(), source_id))
    else:
        db.execute("UPDATE abs_sources SET last_error = ? WHERE id = ?", (error, source_id))


def linked(db: sqlite3.Connection, source_id: str) -> dict[str, str]:
    """item id -> card slug for every book already made into a card."""
    rows = db.execute("SELECT item_id, card_slug FROM abs_card_links WHERE source_id = ?", (source_id,)).fetchall()
    return {r["item_id"]: r["card_slug"] for r in rows}
