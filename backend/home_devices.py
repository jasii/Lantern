"""What a home device remembers about its sign-ins, and the parent lock it keeps.

A sign-in made on a home device is tied to it (`family_device_sessions`), so removing the device ends it.
`own` marks a password sign-in, as opposed to a profile entered from the picker. The lock (`family_devices.locked_at`)
belongs to the device as well as to the session: otherwise picking a profile again would start a session without it.
"""
from __future__ import annotations

import sqlite3
import time

from .auth import REFRESH_EXPIRE_DAYS
from .db import get_db

# A tie must outlive every token of the sign-in; each refresh token lasts REFRESH_EXPIRE_DAYS from when it is issued.
TIE_SECONDS = (REFRESH_EXPIRE_DAYS + 1) * 86400


def init_home_devices(db: sqlite3.Connection) -> None:
    if not any(c["name"] == "own" for c in db.execute("PRAGMA table_info(family_device_sessions)")):
        db.execute("ALTER TABLE family_device_sessions ADD COLUMN own INTEGER NOT NULL DEFAULT 0")
        # Ties used to be dropped after 31 days, while the sign-in could go on for 90.
        db.execute("UPDATE family_device_sessions SET expires_at = expires_at + ?", (TIE_SECONDS - 31 * 86400,))
    if not any(c["name"] == "locked_at" for c in db.execute("PRAGMA table_info(family_devices)")):
        db.execute("ALTER TABLE family_devices ADD COLUMN locked_at REAL")


def tie_session(device_id: str, key: str, *, own: bool) -> None:
    now = time.time()
    with get_db() as db:
        db.execute("DELETE FROM family_device_sessions WHERE expires_at < ?", (now,))
        db.execute(
            "INSERT INTO family_device_sessions (device_id, key, expires_at, own) VALUES (?, ?, ?, ?) "
            "ON CONFLICT(device_id, key) DO UPDATE SET expires_at = excluded.expires_at",
            (device_id, key, now + TIE_SECONDS, int(own)),
        )


def extend_ties(key: str) -> None:
    """The sign-in got new tokens: its ties last as long as they do."""
    with get_db() as db:
        db.execute("UPDATE family_device_sessions SET expires_at = ? WHERE key = ?", (time.time() + TIE_SECONDS, key))


def carry_ties(old_key: str | None, new_key: str) -> None:
    """One sign-in replaced another (a password change): it stays with the same devices."""
    if not old_key:
        return
    with get_db() as db:
        db.execute(
            "INSERT OR REPLACE INTO family_device_sessions (device_id, key, expires_at, own) "
            "SELECT device_id, ?, ?, own FROM family_device_sessions WHERE key = ?",
            (new_key, time.time() + TIE_SECONDS, old_key),
        )


def tied_devices(key: str | None) -> list[dict[str, str]]:
    """The home devices (still there) this sign-in is tied to."""
    if not key:
        return []
    with get_db() as db:
        rows = db.execute(
            "SELECT d.id, d.name, d.household_id FROM family_device_sessions s JOIN family_devices d ON d.id = s.device_id "
            "WHERE s.key = ?",
            (key,),
        ).fetchall()
    return [dict(r) for r in rows]


def set_device_lock(device_ids: list[str], locked: bool) -> None:
    with get_db() as db:
        for device_id in device_ids:
            db.execute("UPDATE family_devices SET locked_at = ? WHERE id = ?", (time.time() if locked else None, device_id))
