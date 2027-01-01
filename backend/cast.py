"""Casting: the family's list of cast devices, each child's casting choice, and the short-lived links a cast device plays from.

A cast speaker or TV fetches audio itself and cannot send Lantern's sign-in, so a person's app asks for a cast session:
a random link for one book, one person and one device. Only a hash of the link's token is stored. Every request that uses
it re-runs the listening checks (rest, shelf, story lock, household access) and the child's casting rules, so a rule
changed after the session was made takes effect at once. Sessions end at sign-out, a password change, deactivation, and
when casting is switched off or the device removed.

Everything pure (validation, the mode check, content types) is at the top; the database helpers follow.
"""
from __future__ import annotations

import hashlib
import mimetypes
import re
import secrets
import sqlite3
import time
from pathlib import Path
from typing import Any

CAST_MODES = ("off", "chosen", "any")
MAX_DEVICES = 50
MAX_SESSIONS_PER_USER = 10
SESSION_SECONDS = 12 * 60 * 60
MAX_NAME = 80

_DEVICE_ID = re.compile(r"^[A-Za-z0-9._:\-]{1,128}$")
_TOKEN = re.compile(r"^[A-Za-z0-9_\-]{43}$")
_TRACK = re.compile(r"^[1-9][0-9]{0,3}$")

AUDIO_TYPES = {
    ".m4a": "audio/mp4",
    ".m4b": "audio/mp4",
    ".mp4": "audio/mp4",
    ".aac": "audio/aac",
    ".mp3": "audio/mpeg",
    ".ogg": "audio/ogg",
    ".opus": "audio/ogg",
    ".flac": "audio/flac",
    ".wav": "audio/wav",
}
IMAGE_TYPES = {".png": "image/png", ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".webp": "image/webp", ".gif": "image/gif"}


# ---------------------------------------------------------------------------
# Pure logic
# ---------------------------------------------------------------------------


def clean_device_id(value: Any) -> str | None:
    """The Cast device ID when it is a plain identifier (letters, digits and . _ : -), else None."""
    return value if isinstance(value, str) and _DEVICE_ID.match(value) else None


def clean_device_name(value: Any) -> str | None:
    """A display name with control characters removed and spaces tidied; None when nothing is left."""
    if not isinstance(value, str):
        return None
    text = " ".join("".join(ch for ch in value if ch.isprintable()).split())[:MAX_NAME]
    return text or None


def clean_mode(value: Any) -> str | None:
    return value if isinstance(value, str) and value in CAST_MODES else None


def valid_token_shape(token: str) -> bool:
    return bool(_TOKEN.match(token or ""))


def parse_track(value: str) -> int | None:
    """A track number written the one plain way ("1", not "01", "+1", "1.0" or " 1"), else None."""
    return int(value) if _TRACK.match(value or "") else None


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def new_token() -> str:
    """256 random bits, URL-safe (43 characters)."""
    return secrets.token_urlsafe(32)


def may_cast(mode: str, allowed_ids: set[str], device_id: str) -> bool:
    """Whether a child with this casting choice may cast to this device."""
    if mode == "any":
        return True
    if mode == "chosen":
        return device_id in allowed_ids
    return False


def audio_content_type(name: str, stored: str | None = None) -> str:
    """The audio type a cast device is told: a stored audio/* type, else by file extension."""
    if stored and stored.lower().startswith("audio/"):
        return stored.split(";")[0].strip().lower()
    ext = Path(name or "").suffix.lower()
    return AUDIO_TYPES.get(ext) or (mimetypes.guess_type("x" + ext)[0] or "audio/mpeg")


def cut_extension(name: str) -> str:
    """The extension a chapter cut gets: MP4 audio always .m4a, everything else keeps its own."""
    ext = Path(name or "").suffix.lower()
    if ext in (".m4a", ".m4b", ".mp4", ""):
        return ".m4a"
    return ext


# ---------------------------------------------------------------------------
# Database
# ---------------------------------------------------------------------------


def init_cast(db: sqlite3.Connection) -> None:
    if not any(c["name"] == "cast_mode" for c in db.execute("PRAGMA table_info(users)")):
        # Casting is off for every child that existed before this, and for every new one.
        db.execute("ALTER TABLE users ADD COLUMN cast_mode TEXT NOT NULL DEFAULT 'off'")
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS cast_devices (
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL,
            name TEXT NOT NULL,
            added_at REAL NOT NULL,
            PRIMARY KEY (household_id, device_id)
        );
        CREATE TABLE IF NOT EXISTS cast_child_devices (
            child_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL,
            PRIMARY KEY (child_id, device_id)
        );
        -- Only a hash of the token is kept.
        CREATE TABLE IF NOT EXISTS cast_sessions (
            id TEXT PRIMARY KEY,
            token_hash TEXT NOT NULL UNIQUE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            household_id TEXT,
            card_slug TEXT NOT NULL,
            device_id TEXT NOT NULL,
            device_name TEXT NOT NULL DEFAULT '',
            sign_in_key TEXT,
            token_version INTEGER NOT NULL DEFAULT 0,
            created_at REAL NOT NULL,
            expires_at REAL NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_cast_sessions_user ON cast_sessions(user_id, created_at);
        """
    )


def list_devices(db: sqlite3.Connection, household_id: str) -> list[dict[str, str]]:
    rows = db.execute(
        "SELECT device_id, name FROM cast_devices WHERE household_id = ? ORDER BY name COLLATE NOCASE, device_id",
        (household_id,),
    ).fetchall()
    return [{"deviceId": r["device_id"], "name": r["name"]} for r in rows]


def child_device_ids(db: sqlite3.Connection, child_id: str) -> list[str]:
    """The devices a child may use, in the order of the family list. Devices no longer in the list never show."""
    rows = db.execute(
        """
        SELECT c.device_id FROM cast_child_devices c
        JOIN cast_devices d ON d.household_id = c.household_id AND d.device_id = c.device_id
        WHERE c.child_id = ? ORDER BY d.name COLLATE NOCASE, d.device_id
        """,
        (child_id,),
    ).fetchall()
    return [r["device_id"] for r in rows]


def child_devices(db: sqlite3.Connection, household_id: str, child_id: str) -> list[dict[str, str]]:
    allowed = set(child_device_ids(db, child_id))
    return [d for d in list_devices(db, household_id) if d["deviceId"] in allowed]


def get_mode(db: sqlite3.Connection, user_id: str) -> str:
    row = db.execute("SELECT cast_mode FROM users WHERE id = ?", (user_id,)).fetchone()
    mode = row["cast_mode"] if row else "off"
    return mode if mode in CAST_MODES else "off"


def set_child_cast(db: sqlite3.Connection, household_id: str, child_id: str, mode: str | None, device_ids: list[str] | None) -> None:
    """Save a child's casting choice; either part may be left out. Sessions that no longer fit end right away."""
    if mode is not None:
        db.execute("UPDATE users SET cast_mode = ? WHERE id = ?", (mode, child_id))
    if device_ids is not None:
        db.execute("DELETE FROM cast_child_devices WHERE child_id = ?", (child_id,))
        db.executemany(
            "INSERT OR IGNORE INTO cast_child_devices (child_id, household_id, device_id) VALUES (?, ?, ?)",
            [(child_id, household_id, d) for d in dict.fromkeys(device_ids)],
        )
    now_mode = get_mode(db, child_id)
    allowed = set(child_device_ids(db, child_id))
    for row in db.execute("SELECT id, device_id FROM cast_sessions WHERE user_id = ?", (child_id,)).fetchall():
        if not may_cast(now_mode, allowed, row["device_id"]):
            db.execute("DELETE FROM cast_sessions WHERE id = ?", (row["id"],))


def remove_device(db: sqlite3.Connection, household_id: str, device_id: str) -> bool:
    """Take a device off the family list, off every child, and end its sessions. False when it was not there."""
    found = db.execute("DELETE FROM cast_devices WHERE household_id = ? AND device_id = ?", (household_id, device_id)).rowcount
    db.execute("DELETE FROM cast_child_devices WHERE household_id = ? AND device_id = ?", (household_id, device_id))
    db.execute("DELETE FROM cast_sessions WHERE household_id = ? AND device_id = ?", (household_id, device_id))
    return bool(found)


def end_sessions(db: sqlite3.Connection, *, user_id: str | None = None, sign_in_keys: list[str] | None = None) -> None:
    """End a person's cast sessions, or the ones made by these sign-ins."""
    if user_id is not None:
        db.execute("DELETE FROM cast_sessions WHERE user_id = ?", (user_id,))
    elif sign_in_keys:
        marks = ",".join("?" for _ in sign_in_keys)
        db.execute(f"DELETE FROM cast_sessions WHERE sign_in_key IN ({marks})", list(sign_in_keys))


def create_session(
    db: sqlite3.Connection, user: dict[str, Any], slug: str, device_id: str, device_name: str, token_version: int
) -> tuple[str, str, float]:
    """(session id, token, expiry). Expired sessions are purged and the person's oldest are dropped over the limit."""
    now = time.time()
    db.execute("DELETE FROM cast_sessions WHERE expires_at <= ?", (now,))
    live = db.execute("SELECT id FROM cast_sessions WHERE user_id = ? ORDER BY created_at, rowid", (user["id"],)).fetchall()
    for row in live[: max(0, len(live) - (MAX_SESSIONS_PER_USER - 1))]:
        db.execute("DELETE FROM cast_sessions WHERE id = ?", (row["id"],))
    token = new_token()
    session_id = "cs-" + secrets.token_hex(8)
    expires = now + SESSION_SECONDS
    db.execute(
        """
        INSERT INTO cast_sessions
        (id, token_hash, user_id, household_id, card_slug, device_id, device_name, sign_in_key, token_version, created_at, expires_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        (
            session_id,
            hash_token(token),
            user["id"],
            user.get("household_id"),
            slug,
            device_id,
            device_name,
            user.get("session_key"),
            token_version,
            now,
            expires,
        ),
    )
    return session_id, token, expires


def find_session(db: sqlite3.Connection, token: str) -> sqlite3.Row | None:
    """The stored row for a token, valid or not. Nothing about its state is decided here."""
    if not valid_token_shape(token):
        return None
    return db.execute("SELECT * FROM cast_sessions WHERE token_hash = ?", (hash_token(token),)).fetchone()


_CAST_PATH = re.compile(r"(/public/cast/)[^/?\s\"']+")


def mask_cast_tokens(text: str) -> str:
    """Hide the token in any text holding a cast link path, for the access log."""
    return _CAST_PATH.sub(r"\1***", text)
