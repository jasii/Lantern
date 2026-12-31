from __future__ import annotations

import json
import os
import re
import sqlite3
import time
from contextlib import contextmanager
from typing import Any, Iterator

import bcrypt

from .config import ADMIN_PASSWORD, ADMIN_PIN, ADMIN_USERNAME, DATA_DIR, DB_PATH
from .plays import init_play_sessions


def hash_secret(secret: str) -> str:
    return bcrypt.hashpw(secret.encode("utf-8"), bcrypt.gensalt()).decode("utf-8")


def verify_secret(secret: str, hashed: str | None) -> bool:
    if not hashed:
        return False
    try:
        return bcrypt.checkpw(secret.encode("utf-8"), hashed.encode("utf-8"))
    except Exception:
        return False


_dummy_hash: str | None = None


def check_password(secret: str, hashed: str | None) -> bool:
    """Like verify_secret, but takes as long when there is no hash, so a sign-in can't tell
    an unknown name or an account without a password from a wrong password by its timing."""
    global _dummy_hash
    if hashed:
        return verify_secret(secret, hashed)
    if _dummy_hash is None:
        _dummy_hash = hash_secret("lantern-timing-placeholder")
    verify_secret(secret, _dummy_hash)
    return False


@contextmanager
def get_db() -> Iterator[sqlite3.Connection]:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(DB_PATH), timeout=30.0, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA foreign_keys=ON;")
    try:
        yield conn
        conn.commit()
    finally:
        conn.close()


def get_setting(db: sqlite3.Connection, key: str, default: str) -> str:
    row = db.execute("SELECT value FROM app_settings WHERE key = ?", (key,)).fetchone()
    return row["value"] if row else default


def set_setting(db: sqlite3.Connection, key: str, value: str) -> None:
    db.execute(
        "INSERT INTO app_settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        (key, value),
    )


def downloads_allowed(db: sqlite3.Connection) -> bool:
    """Whether the .7z archives may be downloaded. Off until an admin turns it on."""
    return get_setting(db, "allow_downloads", "0") == "1"


def init_db() -> None:
    with get_db() as db:
        db.executescript(
            """
            CREATE TABLE IF NOT EXISTS users (
                id TEXT PRIMARY KEY,
                username TEXT NOT NULL,
                password_hash TEXT NOT NULL,
                role TEXT NOT NULL DEFAULT 'kid',
                parent_pin_hash TEXT,
                max_volume INTEGER NOT NULL DEFAULT 100,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS family_devices (
                id TEXT PRIMARY KEY,
                token_hash TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL,
                created_by TEXT NOT NULL,
                created_at REAL NOT NULL,
                last_used_at REAL
            );

            CREATE TABLE IF NOT EXISTS family_device_sessions (
                device_id TEXT NOT NULL,
                key TEXT NOT NULL,
                expires_at REAL NOT NULL,
                PRIMARY KEY (device_id, key)
            );

            CREATE TABLE IF NOT EXISTS revoked_sessions (
                key TEXT PRIMARY KEY,
                expires_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS locked_sessions (
                key TEXT PRIMARY KEY,
                expires_at REAL NOT NULL
            );

            -- A child's session a parent has just unlocked with a PIN; it may browse the whole library for a while.
            CREATE TABLE IF NOT EXISTS parent_unlocked_sessions (
                key TEXT PRIMARY KEY,
                expires_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS api_tokens (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                name TEXT NOT NULL,
                token_hash TEXT NOT NULL,
                last_used_at REAL,
                created_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS webauthn_credentials (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                credential_id TEXT UNIQUE NOT NULL,
                public_key TEXT NOT NULL,
                sign_count INTEGER NOT NULL DEFAULT 0,
                device_name TEXT NOT NULL DEFAULT 'Browser Passkey',
                created_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS active_streams (
                session_id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                username TEXT NOT NULL,
                card_slug TEXT NOT NULL,
                card_title TEXT NOT NULL,
                track_num INTEGER NOT NULL,
                track_title TEXT NOT NULL,
                client_name TEXT NOT NULL DEFAULT 'Web',
                device_id TEXT NOT NULL DEFAULT '',
                ip_address TEXT NOT NULL DEFAULT '',
                position_sec REAL NOT NULL DEFAULT 0,
                duration_sec REAL NOT NULL DEFAULT 0,
                state TEXT NOT NULL DEFAULT 'playing',
                started_at REAL NOT NULL,
                last_heartbeat_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS abs_sessions (
                session_id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                duration_sec REAL NOT NULL DEFAULT 0,
                created_at REAL NOT NULL
            );

            CREATE TABLE IF NOT EXISTS activity_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp REAL NOT NULL,
                user_id TEXT,
                username TEXT,
                event_type TEXT NOT NULL,
                card_slug TEXT,
                card_title TEXT,
                track_num INTEGER,
                client_name TEXT,
                ip_address TEXT,
                details_json TEXT
            );

            CREATE INDEX IF NOT EXISTS idx_logs_ts ON activity_logs(timestamp DESC);
            CREATE INDEX IF NOT EXISTS idx_logs_event ON activity_logs(event_type);

            CREATE TABLE IF NOT EXISTS playback_progress (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                track_num INTEGER NOT NULL DEFAULT 1,
                position_sec REAL NOT NULL DEFAULT 0,
                total_sec REAL NOT NULL DEFAULT 0,
                is_finished INTEGER NOT NULL DEFAULT 0,
                updated_at REAL NOT NULL,
                PRIMARY KEY (user_id, card_slug)
            );

            CREATE TABLE IF NOT EXISTS listening_stats (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                card_title TEXT NOT NULL DEFAULT '',
                play_count INTEGER NOT NULL DEFAULT 0,
                total_listen_sec REAL NOT NULL DEFAULT 0,
                last_played_at REAL NOT NULL DEFAULT 0,
                PRIMARY KEY (user_id, card_slug)
            );

            CREATE TABLE IF NOT EXISTS up_next (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                added_at REAL NOT NULL,
                PRIMARY KEY (user_id, card_slug)
            );

            -- Admin edits on top of the automatic collections.
            CREATE TABLE IF NOT EXISTS collections (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                source TEXT NOT NULL DEFAULT 'manual',
                hidden INTEGER NOT NULL DEFAULT 0,
                auto_name TEXT,
                created_at REAL,
                updated_at REAL
            );
            CREATE UNIQUE INDEX IF NOT EXISTS idx_collections_name ON collections(name COLLATE NOCASE);

            CREATE TABLE IF NOT EXISTS collection_cards (
                collection_id INTEGER NOT NULL REFERENCES collections(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                position INTEGER NOT NULL DEFAULT 0,
                added_at REAL,
                PRIMARY KEY (collection_id, card_slug)
            );

            CREATE TABLE IF NOT EXISTS app_settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS ai_settings (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                provider TEXT NOT NULL DEFAULT 'anthropic',
                model TEXT NOT NULL DEFAULT '',
                base_url TEXT NOT NULL DEFAULT '',
                api_key_enc TEXT,
                enabled INTEGER NOT NULL DEFAULT 0,
                style_rules TEXT,
                updated_at REAL
            );

            CREATE TABLE IF NOT EXISTS ai_suggestions (
                id INTEGER PRIMARY KEY,
                kind TEXT NOT NULL,
                collection_name TEXT NOT NULL,
                collection_key TEXT,
                slugs_json TEXT NOT NULL,
                reason TEXT,
                status TEXT NOT NULL DEFAULT 'pending',
                trigger TEXT NOT NULL,
                created_at REAL NOT NULL,
                decided_at REAL
            );

            -- New uploads waiting for the next AI batch.
            CREATE TABLE IF NOT EXISTS ai_pending (
                card_slug TEXT PRIMARY KEY,
                added_at REAL NOT NULL
            );
            """
        )

        init_play_sessions(db)

        # Lantern Recap: per-user preferences and cached AI lines.
        db.executescript(
            """
            CREATE TABLE IF NOT EXISTS user_prefs (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                key TEXT NOT NULL,
                value TEXT NOT NULL,
                PRIMARY KEY (user_id, key)
            );
            CREATE TABLE IF NOT EXISTS recap_texts (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                year INTEGER NOT NULL,
                stats_hash TEXT NOT NULL,
                lines_json TEXT NOT NULL,
                created_at REAL NOT NULL,
                PRIMARY KEY (user_id, year)
            );

            -- Audiobookshelf-compatible client state.
            CREATE TABLE IF NOT EXISTS abs_bookmarks (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                time REAL NOT NULL,
                title TEXT NOT NULL,
                created_at REAL NOT NULL,
                PRIMARY KEY (user_id, card_slug, time)
            );
            CREATE TABLE IF NOT EXISTS abs_playlists (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                name TEXT NOT NULL,
                description TEXT,
                created_at REAL NOT NULL,
                updated_at REAL NOT NULL
            );
            CREATE TABLE IF NOT EXISTS abs_playlist_items (
                playlist_id TEXT NOT NULL REFERENCES abs_playlists(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                position INTEGER NOT NULL DEFAULT 0,
                added_at REAL NOT NULL,
                PRIMARY KEY (playlist_id, card_slug)
            );
            -- Sessions played offline and synced later; keeps the listened total so re-syncs only add the difference.
            CREATE TABLE IF NOT EXISTS abs_local_sessions (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                card_slug TEXT NOT NULL,
                time_listening REAL NOT NULL DEFAULT 0,
                updated_at REAL NOT NULL
            );
            """
        )
        if not any(c["name"] == "hide_from_continue" for c in db.execute("PRAGMA table_info(playback_progress)")):
            db.execute("ALTER TABLE playback_progress ADD COLUMN hide_from_continue INTEGER NOT NULL DEFAULT 0")

        # Which sign-in started a playback session, so signing out can end its public track link.
        if not any(c["name"] == "sign_in_key" for c in db.execute("PRAGMA table_info(abs_sessions)")):
            db.execute("ALTER TABLE abs_sessions ADD COLUMN sign_in_key TEXT")

        if not any(c["name"] == "token_version" for c in db.execute("PRAGMA table_info(users)")):
            db.execute("ALTER TABLE users ADD COLUMN token_version INTEGER NOT NULL DEFAULT 0")

        # API tokens: older ones stay full and never expire (expires_at NULL, scope 'full').
        if not any(c["name"] == "expires_at" for c in db.execute("PRAGMA table_info(api_tokens)")):
            db.execute("ALTER TABLE api_tokens ADD COLUMN expires_at REAL")
        if not any(c["name"] == "scope" for c in db.execute("PRAGMA table_info(api_tokens)")):
            db.execute("ALTER TABLE api_tokens ADD COLUMN scope TEXT NOT NULL DEFAULT 'full'")

        # Sign-ins made before this time that belong to the family are over (the person was removed from it).
        db.execute(
            """
            CREATE TABLE IF NOT EXISTS membership_revocations (
                user_id TEXT NOT NULL,
                household_id TEXT NOT NULL,
                revoked_at REAL NOT NULL,
                PRIMARY KEY (user_id, household_id)
            )
            """
        )

        if not any(c["name"] == "art" for c in db.execute("PRAGMA table_info(collections)")):
            db.execute("ALTER TABLE collections ADD COLUMN art TEXT")

        for col in ("image_provider", "image_model", "image_key_enc", "image_style"):
            if not any(c["name"] == col for c in db.execute("PRAGMA table_info(ai_settings)")):
                db.execute(f"ALTER TABLE ai_settings ADD COLUMN {col} TEXT")

        # What is known to be wrong with the saved models (ai_models): NULL is not looked at yet, "" is fine.
        for col, kind in (("problem", "TEXT"), ("image_problem", "TEXT"), ("checked_at", "REAL")):
            if not any(c["name"] == col for c in db.execute("PRAGMA table_info(ai_settings)")):
                db.execute(f"ALTER TABLE ai_settings ADD COLUMN {col} {kind}")

        for col in ("avatar", "color", "abs_password_hash"):
            if not any(c["name"] == col for c in db.execute("PRAGMA table_info(users)")):
                db.execute(f"ALTER TABLE users ADD COLUMN {col} TEXT")

        from .parental import init_parental

        init_parental(db)

        from .offline import init_offline

        init_offline(db)

        # Bootstrap default admin if no users exist
        row = db.execute("SELECT COUNT(*) AS cnt FROM users").fetchone()
        if row and row["cnt"] == 0:
            now = time.time()
            db.execute(
                """
                INSERT INTO users (id, username, password_hash, role, parent_pin_hash, max_volume, is_active, created_at)
                VALUES (?, ?, ?, 'admin', ?, 100, 1, ?)
                """,
                (
                    "usr-admin-1",
                    ADMIN_USERNAME,
                    hash_secret(ADMIN_PASSWORD),
                    hash_secret(ADMIN_PIN),
                    now,
                ),
            )

        # After the bootstrap admin, so a fresh install gets its household too.
        from .households import init_households

        init_households(db)

        from .sharing import init_sharing

        init_sharing(db)

        from .submissions import init_submissions

        init_submissions(db)

        from .cast import init_cast

        init_cast(db)

        from .limits import repair_stored_numbers

        repair_stored_numbers(db)

        from .nfc_links import init_nfc_links

        init_nfc_links(db)

        from .abs_sources import init_abs_sources

        init_abs_sources(db)

        from .abs_cards import init_abs_cards

        init_abs_cards(db)

        from .card_overrides import init_card_overrides

        init_card_overrides(db)

        from .icon_store import init_icon_store

        init_icon_store(db)

        from .abs_import import init_abs_import

        init_abs_import(db)

        from .loudness import init_loudness

        init_loudness(db)

        from .store_ages import init_store_ages

        init_store_ages(db)

        from .card_refresh import init_podcast_cards

        init_podcast_cards(db)

        # Last, once every column has been added to `users`: the rebuild copies whatever the table has by then.
        allow_shared_usernames(db)
        db.execute("CREATE INDEX IF NOT EXISTS idx_users_username ON users(username COLLATE NOCASE)")


def _users_username_is_unique(db: sqlite3.Connection) -> bool:
    """True while `users.username` still carries the old UNIQUE constraint (an auto-index made by it)."""
    for idx in db.execute("PRAGMA index_list(users)").fetchall():
        if idx["unique"] and idx["origin"] == "u":
            cols = [c["name"] for c in db.execute(f"PRAGMA index_info({idx['name']})").fetchall()]
            if cols == ["username"]:
                return True
    return False


def _backup_before_shared_names(db: sqlite3.Connection) -> str:
    """Copy the whole database next to it (mode 600) before the rebuild. An existing backup is never overwritten."""
    base = str(DB_PATH)
    path = f"{base}.before-shared-names.bak"
    n = 0
    while os.path.exists(path):
        n += 1
        path = f"{base}.before-shared-names.{n}.bak"
    os.close(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600))
    dest = sqlite3.connect(path)
    try:
        db.backup(dest)
    finally:
        dest.close()
    os.chmod(path, 0o600)
    return path


def allow_shared_usernames(db: sqlite3.Connection) -> bool:
    """Rebuild `users` without the UNIQUE constraint on `username`, once (different families may share a name).

    Follows SQLite's documented table rebuild (create new, copy, drop old, rename). Foreign keys are switched off
    for it, outside any transaction: with them on, dropping `users` would cascade-delete history, devices, passkeys
    and memberships. Everything else on the table is kept: columns added later, other indexes and triggers, and rowids.
    Returns whether a rebuild ran.
    """
    db.commit()
    if not _users_username_is_unique(db):
        return False
    _backup_before_shared_names(db)

    row = db.execute("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'users'").fetchone()
    create_sql, n_unique = re.subn(r"(\busername\s+TEXT)\s+UNIQUE\b", r"\1", row["sql"], count=1, flags=re.IGNORECASE)
    create_sql, n_name = re.subn(
        r"^\s*CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[\"`\[]?users[\"`\]]?",
        "CREATE TABLE users_new",
        create_sql,
        count=1,
        flags=re.IGNORECASE,
    )
    if not (n_unique and n_name):
        raise RuntimeError("Cannot rebuild the users table: its definition is not in the expected form")
    columns = ", ".join(f'"{c["name"]}"' for c in db.execute("PRAGMA table_info(users)").fetchall())
    extras = [
        r["sql"]
        for r in db.execute(
            "SELECT sql FROM sqlite_master WHERE tbl_name = 'users' AND type IN ('index', 'trigger') AND sql IS NOT NULL"
        ).fetchall()
    ]

    db.execute("PRAGMA foreign_keys=OFF")
    try:
        before = [tuple(r) for r in db.execute("PRAGMA foreign_key_check").fetchall()]
        db.execute("BEGIN")
        try:
            db.execute("DROP TABLE IF EXISTS users_new")
            db.execute(create_sql)
            db.execute(f"INSERT INTO users_new (rowid, {columns}) SELECT rowid, {columns} FROM users ORDER BY rowid")
            db.execute("DROP TABLE users")
            db.execute("ALTER TABLE users_new RENAME TO users")
            for sql in extras:
                db.execute(sql)
            after = [tuple(r) for r in db.execute("PRAGMA foreign_key_check").fetchall()]
            if any(v not in before for v in after):
                raise RuntimeError("Rebuilding the users table would break foreign keys; nothing was changed")
            db.execute("COMMIT")
        except BaseException:
            db.execute("ROLLBACK")
            raise
    finally:
        db.execute("PRAGMA foreign_keys=ON")
    return True


def _clip(value: str | None, limit: int) -> str | None:
    return value[:limit] if isinstance(value, str) else value


def log_activity(
    event_type: str,
    *,
    user_id: str | None = None,
    username: str | None = None,
    card_slug: str | None = None,
    card_title: str | None = None,
    track_num: int | None = None,
    client_name: str | None = None,
    ip_address: str | None = None,
    details: dict[str, Any] | None = None,
) -> None:
    # Names, client strings and addresses come from the request: keep what is stored short.
    username = _clip(username, 100)
    client_name = _clip(client_name, 200)
    ip_address = _clip(ip_address, 64)
    with get_db() as db:
        db.execute(
            """
            INSERT INTO activity_logs
            (timestamp, user_id, username, event_type, card_slug, card_title, track_num, client_name, ip_address, details_json)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                time.time(),
                user_id,
                username,
                event_type,
                card_slug,
                card_title,
                track_num,
                client_name,
                ip_address,
                json.dumps(details or {}, ensure_ascii=False),
            ),
        )
