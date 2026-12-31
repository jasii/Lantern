"""One row per play: the source for the admin stats, people and history views."""
from __future__ import annotations

import sqlite3
from typing import Any

from .listening_for import listeners

# Coming back to the same card within this time continues the play instead of starting another.
PLAY_GAP_SECONDS = 30 * 60

# off_limit_sec: the part of listen_sec that doesn't use up a child's daily listening time (a parent played it for them).
_SCHEMA = """
CREATE TABLE play_sessions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    session_key TEXT NOT NULL,
    card_slug TEXT NOT NULL,
    card_title TEXT NOT NULL DEFAULT '',
    track_num INTEGER,
    client_name TEXT NOT NULL DEFAULT '',
    ip_address TEXT NOT NULL DEFAULT '',
    device_name TEXT NOT NULL DEFAULT '',
    started_at REAL NOT NULL,
    last_at REAL NOT NULL,
    listen_sec REAL NOT NULL DEFAULT 0,
    estimated INTEGER NOT NULL DEFAULT 0,
    off_limit_sec REAL NOT NULL DEFAULT 0
)
"""


def init_play_sessions(db: sqlite3.Connection) -> None:
    if db.execute("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'play_sessions'").fetchone():
        columns = {c["name"] for c in db.execute("PRAGMA table_info(play_sessions)")}
        if "device_name" not in columns:
            db.execute("ALTER TABLE play_sessions ADD COLUMN device_name TEXT NOT NULL DEFAULT ''")
        if "off_limit_sec" not in columns:
            db.execute("ALTER TABLE play_sessions ADD COLUMN off_limit_sec REAL NOT NULL DEFAULT 0")
        return
    db.execute(_SCHEMA)
    db.execute("CREATE INDEX idx_plays_started ON play_sessions(started_at DESC)")
    db.execute("CREATE INDEX idx_plays_user_card ON play_sessions(user_id, card_slug, last_at DESC)")
    _import_old_stats(db)


def _import_old_stats(db: sqlite3.Connection) -> None:
    """Rebuild past plays from the per-card totals and the stream log.

    The log has start times but no durations, so each card's known total is shared
    across its plays by how many tracks each one started. Those rows are marked estimated.
    """
    for stat in db.execute("SELECT * FROM listening_stats WHERE total_listen_sec > 0").fetchall():
        logs = db.execute(
            """
            SELECT timestamp, track_num, client_name, ip_address FROM activity_logs
            WHERE event_type = 'stream_start' AND user_id = ? AND card_slug = ? ORDER BY timestamp
            """,
            (stat["user_id"], stat["card_slug"]),
        ).fetchall()
        groups: list[list[sqlite3.Row]] = []
        for log in logs:
            if groups and log["timestamp"] - groups[-1][-1]["timestamp"] <= PLAY_GAP_SECONDS:
                groups[-1].append(log)
            else:
                groups.append([log])

        if groups:
            plays = [
                (
                    g[-1]["track_num"], g[-1]["client_name"] or "", g[-1]["ip_address"] or "",
                    g[0]["timestamp"], g[-1]["timestamp"], stat["total_listen_sec"] * len(g) / len(logs),
                    1 if len(groups) > 1 else 0,
                )
                for g in groups
            ]
        else:
            last = stat["last_played_at"]
            plays = [(None, "", "", last - stat["total_listen_sec"], last, stat["total_listen_sec"], 1)]

        db.executemany(
            """
            INSERT INTO play_sessions
            (user_id, session_key, card_slug, card_title, track_num, client_name, ip_address, started_at, last_at, listen_sec, estimated)
            VALUES (?, 'import', ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            [(stat["user_id"], stat["card_slug"], stat["card_title"], *p) for p in plays],
        )


def record_listen(
    db: sqlite3.Connection,
    *,
    user: dict[str, Any],
    session_key: str,
    card_slug: str,
    card_title: str,
    track_num: int | None,
    client_name: str,
    ip_address: str,
    listen_sec: float,
    now: float,
    device_name: str = "",
    join_after: float | None = None,
) -> None:
    """Add listening time for everyone this person's plays count for (themselves, unless a parent chose otherwise)."""
    for listener_id, uses_daily_time in listeners(db, user).items():
        _record_for(
            db, listener_id, session_key=session_key, card_slug=card_slug, card_title=card_title, track_num=track_num,
            client_name=client_name, ip_address=ip_address, listen_sec=listen_sec, now=now, device_name=device_name, join_after=join_after,
            off_limit_sec=0.0 if uses_daily_time else listen_sec,
        )


def _record_for(
    db: sqlite3.Connection,
    user_id: str,
    *,
    session_key: str,
    card_slug: str,
    card_title: str,
    track_num: int | None,
    client_name: str,
    ip_address: str,
    listen_sec: float,
    now: float,
    device_name: str,
    join_after: float | None,
    off_limit_sec: float,
) -> None:
    """Add listening time to one person's current play, starting a new one when needed."""
    play = db.execute(
        """
        SELECT id FROM play_sessions
        WHERE user_id = ? AND card_slug = ? AND session_key = ? AND last_at >= ?
        ORDER BY last_at DESC LIMIT 1
        """,
        (user_id, card_slug, session_key, join_after if join_after is not None else now - PLAY_GAP_SECONDS),
    ).fetchone()
    if play:
        db.execute(
            """
            UPDATE play_sessions
            SET last_at = MAX(last_at, ?), listen_sec = listen_sec + ?, off_limit_sec = off_limit_sec + ?, track_num = COALESCE(?, track_num)
            WHERE id = ?
            """,
            (now, listen_sec, off_limit_sec, track_num, play["id"]),
        )
    else:
        db.execute(
            """
            INSERT INTO play_sessions
            (user_id, session_key, card_slug, card_title, track_num, client_name, ip_address, device_name, started_at, last_at, listen_sec, off_limit_sec)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                user_id, session_key, card_slug, card_title, track_num, client_name, ip_address, device_name,
                now - listen_sec, now, listen_sec, off_limit_sec,
            ),
        )

    # Per-card totals, used to sort each person's library.
    db.execute(
        """
        INSERT INTO listening_stats (user_id, card_slug, card_title, play_count, total_listen_sec, last_played_at)
        VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT(user_id, card_slug) DO UPDATE SET
            card_title = COALESCE(NULLIF(excluded.card_title, ''), listening_stats.card_title),
            play_count = listening_stats.play_count + excluded.play_count,
            total_listen_sec = listening_stats.total_listen_sec + excluded.total_listen_sec,
            last_played_at = MAX(listening_stats.last_played_at, excluded.last_played_at)
        """,
        (user_id, card_slug, card_title, 0 if play else 1, listen_sec, now),
    )
