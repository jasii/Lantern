"""Bounds for the numbers and text that players report. A stored infinity can't be sent as JSON again, so one bad
report would break every page that lists it."""
from __future__ import annotations

import math
import sqlite3
from typing import Any

# About 115 days: far longer than any book, short enough to stay an ordinary number everywhere.
MAX_SECONDS = 10_000_000.0
MAX_TRACK = 100_000
# One offline session of an Audiobookshelf app can't claim more listening than this.
MAX_SESSION_LISTEN = 7 * 86400.0
MAX_TEXT = 300


def number(value: Any) -> float | None:
    """A finite number, or None."""
    try:
        out = None if value is None else float(value)
    except (TypeError, ValueError, OverflowError):
        return None
    return out if out is not None and math.isfinite(out) else None


def seconds(value: Any) -> float | None:
    """A place in, or length of, a recording: 0 at least, and None for anything that can't be one."""
    out = number(value)
    if out is None or out > MAX_SECONDS:
        return None
    return max(0.0, out)


def text(value: Any, longest: int = MAX_TEXT) -> str:
    return "" if value is None else str(value)[:longest]


def repair_stored_numbers(db: sqlite3.Connection) -> None:
    """Undo what was stored before these bounds: infinite or impossible positions and listening times."""
    db.execute("UPDATE playback_progress SET position_sec = 0 WHERE abs(position_sec) > ?", (MAX_SECONDS,))
    db.execute("UPDATE playback_progress SET total_sec = 0 WHERE abs(total_sec) > ?", (MAX_SECONDS,))
    db.execute("UPDATE playback_progress SET track_num = 1 WHERE track_num NOT BETWEEN 0 AND ?", (MAX_TRACK,))
    db.execute("DELETE FROM abs_bookmarks WHERE abs(time) > ?", (MAX_SECONDS,))
    db.execute("DELETE FROM active_streams WHERE abs(position_sec) > ? OR abs(duration_sec) > ?", (MAX_SECONDS, MAX_SECONDS))
    # Totals add up over years, so only what can't be a real total is undone.
    never = 1e12
    db.execute("UPDATE play_sessions SET listen_sec = 0 WHERE abs(listen_sec) > ?", (never,))
    db.execute(
        """
        UPDATE listening_stats SET total_listen_sec = COALESCE(
            (SELECT SUM(p.listen_sec) FROM play_sessions p
             WHERE p.user_id = listening_stats.user_id AND p.card_slug = listening_stats.card_slug), 0
        ) WHERE abs(total_listen_sec) > ?
        """,
        (never,),
    )
    db.execute("UPDATE abs_local_sessions SET time_listening = 0 WHERE abs(time_listening) > ?", (never,))
