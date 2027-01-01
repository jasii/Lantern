"""SHA-256 checksums of the audio files of Audiobookshelf cards, for the card page's manifest.

One background worker streams each file from Audiobookshelf and hashes it without writing it to disk, one file at a
time so it does not slow playback. A checksum only counts while the file's size still matches the size stored on the
card. A failure or a short read stores nothing, is logged without the key or the address, and is tried again after a
delay. Until a checksum is known the manifest says null, never a made-up value.
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import sqlite3
import threading
import time
from typing import Any

from . import abs_source_client as remote
from . import abs_sources as sources
from .abs_source_client import AbsError
from .db import get_db

READ_BYTES = 65536
# Wait this long before trying a failed file again, doubling for each failure up to the cap.
RETRY_SECONDS = 300
RETRY_CAP_SECONDS = 3600
# With nothing to do, look again after this long even if nobody woke the worker.
IDLE_SECONDS = 3600


def init_table(db: sqlite3.Connection) -> None:
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS abs_audio_hashes (
            source_id TEXT NOT NULL,
            item_id TEXT NOT NULL,
            ino TEXT NOT NULL,
            size INTEGER NOT NULL,
            sha256 TEXT NOT NULL,
            bytes INTEGER NOT NULL,
            PRIMARY KEY (source_id, item_id, ino)
        )
        """
    )


def known(db: sqlite3.Connection, source_id: str, item_id: str) -> dict[str, tuple[int, str, int]]:
    """ino -> (size it was hashed at, sha256, bytes) for one book."""
    rows = db.execute("SELECT ino, size, sha256, bytes FROM abs_audio_hashes WHERE source_id = ? AND item_id = ?", (source_id, item_id))
    return {r["ino"]: (r["size"], r["sha256"], r["bytes"]) for r in rows}


def checksum(have: dict[str, tuple[int, str, int]], track: dict[str, Any]) -> str | None:
    """The sha256 of this stored track, or None when not known yet or the file's size has changed since."""
    found = have.get(str(track.get("ino") or ""))
    size = int(track.get("size") or 0)
    return found[1] if found and size > 0 and found[0] == size else None


def pending(db: sqlite3.Connection) -> list[tuple[str, str, str, int]]:
    """(source id, item id, ino, size) of every audio file with a known size and no usable checksum."""
    out = []
    for row in db.execute("SELECT source_id, item_id, tracks FROM abs_cards ORDER BY created_at, slug").fetchall():
        have = known(db, row["source_id"], row["item_id"])
        for t in json.loads(row["tracks"] or "[]"):
            if t.get("ino") and int(t.get("size") or 0) > 0 and checksum(have, t) is None:
                out.append((row["source_id"], row["item_id"], str(t["ino"]), int(t["size"])))
    return out


def has_pending(db: sqlite3.Connection, source_id: str, item_id: str, tracks: list[dict[str, Any]]) -> bool:
    have = known(db, source_id, item_id)
    return any(t.get("ino") and int(t.get("size") or 0) > 0 and checksum(have, t) is None for t in tracks)


def forget(db: sqlite3.Connection, source_id: str, item_id: str, keep: set[str] | None = None) -> None:
    """Drops a book's checksums, except for the files whose ino is in `keep`."""
    for ino in set(known(db, source_id, item_id)) - (keep or set()):
        db.execute("DELETE FROM abs_audio_hashes WHERE source_id = ? AND item_id = ? AND ino = ?", (source_id, item_id, ino))


_stop = threading.Event()
_wake: asyncio.Event | None = None
_loop: asyncio.AbstractEventLoop | None = None


def wake() -> None:
    """Tells the worker there may be new files to hash (after a card is made or refreshed). Safe from any thread."""
    if _wake is not None and _loop is not None and not _loop.is_closed():
        _loop.call_soon_threadsafe(_wake.set)


def _hash_file(source: sqlite3.Row, item_id: str, ino: str, size: int) -> tuple[str, int]:
    """(sha256, bytes) of the whole file, read as a stream. Raises when it can't be read, is not `size` bytes long, or
    the worker is told to stop."""
    try:
        client, res = remote.open_file(source["base_url"], source["api_key"], item_id, ino, None)
    except AbsError:
        raise OSError("could not reach the server") from None
    try:
        if res.status_code != 200:
            raise OSError(f"the server answered {res.status_code}")
        digest = hashlib.sha256()
        count = 0
        for chunk in res.iter_raw(READ_BYTES):
            if _stop.is_set():
                raise InterruptedError("stopped")
            digest.update(chunk)
            count += len(chunk)
        if count != size:
            raise OSError("the file is not the size the card has stored")
        return digest.hexdigest(), count
    finally:
        res.close()
        client.close()


async def hash_next(retry_at: dict[tuple[str, str, str], tuple[float, float]]) -> float | None:
    """Hashes one waiting file. Returns None when a file was tried (done or failed), or the number of seconds until
    the soonest failed file may be tried again (a large number when nothing is waiting).

    `retry_at` remembers (when to try again, the delay used) for the files that failed."""
    now = time.time()
    with get_db() as db:
        waiting = pending(db)
    soonest = float(IDLE_SECONDS)
    for source_id, item_id, ino, size in waiting:
        key = (source_id, item_id, ino)
        due, delay = retry_at.get(key, (0.0, 0.0))
        if due > now:
            soonest = min(soonest, due - now)
            continue
        with get_db() as db:
            source = sources.get(db, source_id)
        try:
            if not source:
                raise OSError("the server is gone")
            sha, count = await asyncio.to_thread(_hash_file, source, item_id, ino, size)
            with get_db() as db:
                db.execute(
                    "INSERT OR REPLACE INTO abs_audio_hashes (source_id, item_id, ino, size, sha256, bytes) VALUES (?, ?, ?, ?, ?, ?)",
                    (source_id, item_id, ino, size, sha, count),
                )
            retry_at.pop(key, None)
        except InterruptedError:
            return float(IDLE_SECONDS)
        except Exception as exc:
            # Never the key or the address: only what kind of failure it was.
            print(f"[warn] Could not work out an audio checksum: {type(exc).__name__}")
            delay = min(max(delay * 2, RETRY_SECONDS), RETRY_CAP_SECONDS)
            retry_at[key] = (time.time() + delay, delay)
        return None
    return soonest


async def run() -> None:
    """The worker: hashes what is missing (at startup that covers existing cards and restarts), then waits to be woken.
    Never raises; cancelled and stopped at shutdown."""
    global _wake, _loop
    _stop.clear()
    _wake, _loop = asyncio.Event(), asyncio.get_running_loop()
    retry_at: dict[tuple[str, str, str], tuple[float, float]] = {}
    try:
        while not _stop.is_set():
            _wake.clear()  # before looking, so a wake-up during the work is not lost
            try:
                wait = await hash_next(retry_at)
            except sqlite3.OperationalError as exc:
                print(f"[warn] Audio checksum worker could not read the database: {exc}")
                wait = RETRY_SECONDS
            except Exception as exc:
                print(f"[warn] Audio checksum worker problem: {type(exc).__name__}")
                wait = RETRY_SECONDS
            if wait is None:
                continue
            try:
                await asyncio.wait_for(_wake.wait(), timeout=max(1.0, wait))
            except asyncio.TimeoutError:
                pass
    finally:
        _wake = _loop = None


def stop() -> None:
    """Tells a running hash to give up at its next chunk (the task itself is cancelled by the caller)."""
    _stop.set()
