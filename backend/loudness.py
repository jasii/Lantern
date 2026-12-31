"""How loud each book is, measured in the background, so the apps can even out the volume between books.

One worker measures one audio file at a time, at low priority (`nice`, one ffmpeg thread, only the audio stream
decoded, a pause between files), and not while someone is listening. For each file it stores the integrated loudness
(LUFS) and the true peak (dBTP), next to a fingerprint of the file, so a changed file is measured again. Audio files
are never changed. A file that can't be measured is tried again after a growing delay, three times at most; after
that it is left alone until the file changes.

An archive's audio is unpacked, and an Audiobookshelf book's audio is fetched (with the same size cap as casting),
into a private folder outside the audio cache, so it never pushes out what people are playing. The file is deleted
right after it is measured, also after an error, and leftovers are removed at startup.

A book gets one gain (see `book_gain`), sent to the apps as `gainDb`: null until the book is measured.
"""
from __future__ import annotations

import asyncio
import json
import math
import re
import shutil
import sqlite3
import subprocess
import tempfile
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import abs_source_client as remote
from . import abs_sources as sources
from . import archives, db as database
from .abs_source_client import AbsError
from .config import ARCHIVES_DIR, CAST_REMOTE_MAX_BYTES, FFMPEG_AUDIO_FORMATS, LOUDNESS_SCAN
from .db import get_db

# Where the apps aim: the level audio_prep.py already normalises to.
TARGET_LUFS = -16.0
# The loudest a sample may get once the gain is applied.
PEAK_CEILING_DB = -1.0
MAX_GAIN_DB = 12.0
# Below this the file is silence (ffmpeg says -70 for a silent file).
SILENCE_LUFS = -69.0
# Unmeasured files are left out of a book's gain only when the measured ones cover at least this share of the length.
MIN_COVERAGE = 0.5

MAX_TRIES = 3
RETRY_SECONDS = 300
RETRY_CAP_SECONDS = 6 * 3600
PAUSE_SECONDS = 5.0
BUSY_SECONDS = 60.0
IDLE_SECONDS = 1800
# Someone counts as listening when their player reported this recently.
LISTENING_SECONDS = 120
MEASURE_MIN_SECONDS = 300
# Free space that must stay after the unpacked file is written.
DISK_MARGIN_BYTES = 256 * 1024 * 1024
# Used when the size of an archive's file is not known.
UNKNOWN_SIZE_BYTES = 512 * 1024 * 1024


def init_loudness(db: sqlite3.Connection) -> None:
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS audio_loudness (
            slug TEXT NOT NULL,
            file_track INTEGER NOT NULL,
            fingerprint TEXT NOT NULL,
            lufs REAL,
            peak REAL,
            measured_at REAL,
            failures INTEGER NOT NULL DEFAULT 0,
            fail_reason TEXT NOT NULL DEFAULT '',
            next_try REAL NOT NULL DEFAULT 0,
            PRIMARY KEY (slug, file_track)
        )
        """
    )


# ---------------------------------------------------------------------------
# Pure logic
# ---------------------------------------------------------------------------


@dataclass
class FileLoudness:
    """What is known about one audio file of a book. `state` is measured, silent, failed (gave up) or pending."""

    duration: float
    state: str
    lufs: float | None = None
    peak: float | None = None


def _finite(value: Any) -> float | None:
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) else None


def book_gain(files: list[FileLoudness]) -> float | None:
    """The gain in dB for a whole book, or None when it can't be told yet.

    The files' energy is averaged, weighted by length, and the gain moves that average to TARGET_LUFS. It is lowered
    when the loudest peak plus the gain would pass PEAK_CEILING_DB, kept within +-12 dB and rounded to 0.1.
    It is None until every file is measured; files that were given up on are left out when the measured ones cover at
    least half the book's length. Silent files are left out of the average. A book with no sound at all has none.
    """
    if not files:
        return None
    weight = lambda f: f.duration if f.duration > 0 else 1.0  # noqa: E731
    if any(f.state == "pending" for f in files):
        return None
    done = [f for f in files if f.state in ("measured", "silent")]
    if len(done) < len(files):
        covered = sum(weight(f) for f in done)
        if covered < MIN_COVERAGE * sum(weight(f) for f in files):
            return None
    heard = [(weight(f), lufs) for f in done if f.state == "measured" and (lufs := _finite(f.lufs)) is not None and lufs > SILENCE_LUFS]
    if not heard:
        return None
    total = sum(w for w, _ in heard)
    energy = sum(w * 10 ** (lufs / 10) for w, lufs in heard) / total
    gain = TARGET_LUFS - 10 * math.log10(energy)
    peaks = [p for f in done if f.state == "measured" and (p := _finite(f.peak)) is not None]
    gain = max(-MAX_GAIN_DB, min(MAX_GAIN_DB, gain))
    if peaks:
        gain = min(gain, PEAK_CEILING_DB - max(peaks))
    gain = round(gain, 1)
    if peaks and max(peaks) + gain > PEAK_CEILING_DB + 1e-9:
        gain = math.floor((PEAK_CEILING_DB - max(peaks)) * 10) / 10  # rounding went past the ceiling
    gain = max(-MAX_GAIN_DB, min(MAX_GAIN_DB, gain))
    return gain + 0.0  # never -0.0


_SUMMARY_I = re.compile(r"Integrated loudness:\s*I:\s*(-?inf|-?[\d.]+|nan)\s*LUFS", re.I)
_SAFE_EXT = re.compile(r"\.[A-Za-z0-9]{1,5}")
_SUMMARY_PEAK = re.compile(r"True peak:\s*Peak:\s*(-?inf|-?[\d.]+|nan)\s*dBFS", re.I)


def parse_summary(text: str) -> tuple[float | None, float | None]:
    """(LUFS, true peak) from the summary ffmpeg's ebur128 filter prints. A silent file has no peak, and a value that
    is not a number comes back as None. Raises ValueError when there is no summary at all."""
    tail = text[text.rfind("Summary:"):] if "Summary:" in text else ""
    loud = _SUMMARY_I.search(tail)
    if not loud:
        raise ValueError("no loudness in the output")
    peak = _SUMMARY_PEAK.search(tail)
    lufs = _finite(loud.group(1))
    return (lufs if lufs is not None and lufs > SILENCE_LUFS else None), (_finite(peak.group(1)) if peak else None)


def retry_delay(failures: int) -> float:
    """Seconds to wait after this many failures in a row."""
    return min(RETRY_SECONDS * 2 ** max(0, failures - 1), RETRY_CAP_SECONDS)


# ---------------------------------------------------------------------------
# What there is to measure
# ---------------------------------------------------------------------------


@dataclass
class Job:
    slug: str
    file_track: int
    fingerprint: str
    duration: float
    size: int | None
    # Archive: the archive's file name and the member to unpack. Audiobookshelf: the book it comes from and the file.
    archive: str = ""
    member: str = ""
    source_id: str = ""
    item_id: str = ""
    ino: str = ""
    ext: str = ""


def _abs_stored(db: sqlite3.Connection) -> dict[str, dict[str, Any]]:
    return {
        r["slug"]: {"source_id": r["source_id"], "item_id": r["item_id"], "tracks": json.loads(r["tracks"] or "[]")}
        for r in db.execute("SELECT slug, source_id, item_id, tracks FROM abs_cards")
    }


def jobs_for(card: dict[str, Any], stored: dict[str, Any] | None) -> list[Job]:
    """One job per audio file of the card, with the fingerprint that says whether the file is still the same."""
    out = []
    files = card.get("tracks") or []
    if card.get("source") == "audiobookshelf":
        if not stored:
            return []
        for i, t in enumerate(files):
            kept = stored["tracks"][i] if i < len(stored["tracks"]) else {}
            if not kept.get("ino"):
                continue
            size = int(kept.get("size") or 0)
            out.append(
                Job(
                    card["slug"], int(t["num"]), f"abs:{stored['source_id']}:{stored['item_id']}:{kept['ino']}:{size}",
                    float(t.get("duration") or 0), size or None, source_id=stored["source_id"], item_id=stored["item_id"],
                    ino=str(kept["ino"]), ext=Path(str(t.get("audioFileName") or "")).suffix,
                )
            )
        return out
    for t in files:
        member = t.get("audioMember")
        if not member or not card.get("archiveName"):
            continue
        size = t.get("bytes")
        out.append(
            Job(
                card["slug"], int(t["num"]), f"7z:{card.get('archiveSize')}:{member}:{size}:{t.get('sha256') or ''}",
                float(t.get("duration") or 0), int(size) if size else None, archive=card["archiveName"], member=member,
                ext=Path(member).suffix,
            )
        )
    return out


def _states(db: sqlite3.Connection) -> dict[tuple[str, int], sqlite3.Row]:
    return {(r["slug"], r["file_track"]): r for r in db.execute("SELECT * FROM audio_loudness")}


def _file_state(row: sqlite3.Row | None, job: Job) -> FileLoudness:
    if row is None or row["fingerprint"] != job.fingerprint:
        return FileLoudness(job.duration, "pending")
    if row["measured_at"] is not None:
        return FileLoudness(job.duration, "measured" if row["lufs"] is not None else "silent", row["lufs"], row["peak"])
    return FileLoudness(job.duration, "failed" if row["failures"] >= MAX_TRIES else "pending")


def gains(db: sqlite3.Connection, cards: list[dict[str, Any]]) -> dict[str, float | None]:
    """slug -> gain in dB (None when not known yet) for these cards. Two queries however many cards there are."""
    rows = _states(db)
    stored = _abs_stored(db) if any(c.get("source") == "audiobookshelf" for c in cards) else {}
    out: dict[str, float | None] = {}
    for card in cards:
        jobs = jobs_for(card, stored.get(card["slug"]))
        out[card["slug"]] = book_gain([_file_state(rows.get((j.slug, j.file_track)), j) for j in jobs]) if jobs else None
    return out


def counts(db: sqlite3.Connection, cards: list[dict[str, Any]]) -> dict[str, int]:
    """For the admin: how many audio files there are, and how many are measured (silent ones count) or given up on."""
    rows = _states(db)
    stored = _abs_stored(db) if any(c.get("source") == "audiobookshelf" for c in cards) else {}
    total = measured = failed = 0
    for card in cards:
        for j in jobs_for(card, stored.get(card["slug"])):
            total += 1
            state = _file_state(rows.get((j.slug, j.file_track)), j).state
            measured += state in ("measured", "silent")
            failed += state == "failed"
    return {"files": total, "measured": measured, "failed": failed}


def forget(db: sqlite3.Connection, slug: str) -> None:
    db.execute("DELETE FROM audio_loudness WHERE slug = ?", (slug,))


# ---------------------------------------------------------------------------
# Measuring
# ---------------------------------------------------------------------------


class Deferred(Exception):
    """Not now (no room on the disk): try again later without counting it as a failure."""


class Gone(Exception):
    """The source of the audio is not there (any more): not the file's fault, so not counted either."""


def scan_dir() -> Path:
    return database.DATA_DIR / "loudness-tmp"


def clean_leftovers() -> None:
    """Removes what a run that was stopped in the middle left behind."""
    shutil.rmtree(scan_dir(), ignore_errors=True)


_stop = threading.Event()
_wake: asyncio.Event | None = None
_loop: asyncio.AbstractEventLoop | None = None


def wake() -> None:
    """Tells the worker there may be new files (after a card is made or refreshed). Safe from any thread."""
    if _wake is not None and _loop is not None and not _loop.is_closed():
        _loop.call_soon_threadsafe(_wake.set)


def ffmpeg_args(path: Path) -> list[str]:
    args = [
        "ffmpeg", "-nostdin", "-hide_banner", "-nostats", "-v", "info", "-threads", "1",
        "-format_whitelist", FFMPEG_AUDIO_FORMATS, "-i", str(path.resolve()),
        "-map", "0:a:0", "-vn", "-af", "ebur128=peak=true:framelog=quiet", "-f", "null", "-",
    ]
    nice = shutil.which("nice")
    return [nice, "-n", "19", *args] if nice else args


def measure_file(path: Path, duration: float) -> tuple[float | None, float | None]:
    """(LUFS, true peak) of one audio file. Raises OSError (the reason is short, never a path), InterruptedError when told
    to stop."""
    if not shutil.which("ffmpeg"):
        raise OSError("ffmpeg is not installed")
    timeout = max(MEASURE_MIN_SECONDS, 120 + duration)
    try:
        proc = subprocess.Popen(ffmpeg_args(path), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    except OSError:
        raise OSError("ffmpeg could not start") from None
    started = time.monotonic()
    try:
        while True:
            try:
                _, err = proc.communicate(timeout=0.5)
                break
            except subprocess.TimeoutExpired:
                if _stop.is_set():
                    raise InterruptedError("stopped") from None
                if time.monotonic() - started > timeout:
                    raise OSError("ffmpeg took too long") from None
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.communicate()
    text = err.decode("utf-8", "replace")
    if proc.returncode != 0:
        raise OSError("ffmpeg could not read the file")
    try:
        return parse_summary(text)
    except ValueError:
        raise OSError("ffmpeg gave no loudness") from None


def _room_for(folder: Path, size: int | None) -> None:
    folder.mkdir(parents=True, exist_ok=True)
    need = (size or UNKNOWN_SIZE_BYTES) + DISK_MARGIN_BYTES
    if shutil.disk_usage(folder).free < need:
        raise Deferred("not enough free disk space")


def _unpack(job: Job, dest: Path) -> None:
    archive = ARCHIVES_DIR / job.archive
    if not archive.is_file():
        raise Gone("the archive is gone")
    archives._extract_member(archive, job.member, dest)
    if not dest.is_file() or dest.stat().st_size == 0:
        raise OSError("the audio could not be unpacked")


def _fetch(job: Job, dest: Path) -> None:
    """Fetches an Audiobookshelf file, stopping once it is over the size cap."""
    with get_db() as db:
        source = sources.get(db, job.source_id)
    if not source:
        raise Gone("the server is gone")
    try:
        client, res = remote.open_file(source["base_url"], source["api_key"], job.item_id, job.ino, None)
    except AbsError:
        raise OSError("could not reach the server") from None
    try:
        if res.status_code != 200:
            raise OSError(f"the server answered {res.status_code}")
        declared = res.headers.get("content-length", "")
        if declared.isdigit() and int(declared) > CAST_REMOTE_MAX_BYTES:
            raise PermissionError("the file is too large")
        total = 0
        with dest.open("wb") as out:
            for chunk in res.iter_raw(65536):
                if _stop.is_set():
                    raise InterruptedError("stopped")
                total += len(chunk)
                if total > CAST_REMOTE_MAX_BYTES:
                    raise PermissionError("the file is too large")
                out.write(chunk)
        if total == 0:
            raise OSError("the server sent nothing")
    finally:
        res.close()
        client.close()


def measure_job(job: Job) -> tuple[float | None, float | None]:
    """Gets the audio into a private folder, measures it and deletes it again, whatever happens."""
    folder = scan_dir()
    _room_for(folder, job.size)
    work = Path(tempfile.mkdtemp(prefix="m-", dir=folder))
    try:
        ext = job.ext if _SAFE_EXT.fullmatch(job.ext or "") else ".m4a"
        path = work / f"audio{ext}"
        if job.archive:
            _unpack(job, path)
        else:
            _fetch(job, path)
        return measure_file(path, job.duration)
    finally:
        shutil.rmtree(work, ignore_errors=True)


def listening_now(db: sqlite3.Connection) -> bool:
    row = db.execute(
        "SELECT 1 FROM active_streams WHERE state = 'playing' AND last_heartbeat_at > ? LIMIT 1", (time.time() - LISTENING_SECONDS,)
    ).fetchone()
    return row is not None


def _save(db: sqlite3.Connection, job: Job, lufs: float | None, peak: float | None) -> None:
    db.execute(
        "INSERT OR REPLACE INTO audio_loudness (slug, file_track, fingerprint, lufs, peak, measured_at, failures, fail_reason, next_try) "
        "VALUES (?, ?, ?, ?, ?, ?, 0, '', 0)",
        (job.slug, job.file_track, job.fingerprint, lufs, peak, time.time()),
    )


def _save_failure(db: sqlite3.Connection, job: Job, previous: sqlite3.Row | None, reason: str, final: bool = False) -> None:
    same = previous is not None and previous["fingerprint"] == job.fingerprint
    failures = MAX_TRIES if final else (previous["failures"] if same else 0) + 1
    db.execute(
        "INSERT OR REPLACE INTO audio_loudness (slug, file_track, fingerprint, lufs, peak, measured_at, failures, fail_reason, next_try) "
        "VALUES (?, ?, ?, NULL, NULL, NULL, ?, ?, ?)",
        (job.slug, job.file_track, job.fingerprint, failures, reason[:200], time.time() + retry_delay(failures)),
    )


def waiting(db: sqlite3.Connection, cards: list[dict[str, Any]], now: float) -> tuple[list[Job], float]:
    """The files that need measuring now, and the seconds until the soonest one that failed may be tried again."""
    rows = _states(db)
    stored = _abs_stored(db) if any(c.get("source") == "audiobookshelf" for c in cards) else {}
    due: list[Job] = []
    soonest = float(IDLE_SECONDS)
    for card in cards:
        for job in jobs_for(card, stored.get(card["slug"])):
            row = rows.get((job.slug, job.file_track))
            if row is None or row["fingerprint"] != job.fingerprint:
                due.append(job)
            elif row["measured_at"] is None and row["failures"] < MAX_TRIES:
                if row["next_try"] <= now:
                    due.append(job)
                else:
                    soonest = min(soonest, row["next_try"] - now)
    return due, soonest


async def measure_next(deferred: dict[tuple[str, int], float]) -> float | None:
    """Measures one waiting file. Returns None when a file was tried (done or failed), else the seconds to wait.

    `deferred` remembers, until when, the files that could not be tried yet for a reason that is not their fault."""
    now = time.time()
    with get_db() as db:
        if listening_now(db):
            return BUSY_SECONDS
    cards = await asyncio.to_thread(archives.build_library)
    with get_db() as db:
        if cards:
            live = {c["slug"] for c in cards}
            for slug in {r["slug"] for r in db.execute("SELECT DISTINCT slug FROM audio_loudness")} - live:
                forget(db, slug)
        due, soonest = waiting(db, cards, now)
        rows = _states(db)
    for job in due:
        key = (job.slug, job.file_track)
        if deferred.get(key, 0) > now:
            soonest = min(soonest, deferred[key] - now)
            continue
        try:
            lufs, peak = await asyncio.to_thread(measure_job, job)
            with get_db() as db:
                _save(db, job, lufs, peak)
            deferred.pop(key, None)
        except InterruptedError:
            return float(IDLE_SECONDS)
        except (Deferred, Gone):
            deferred[key] = time.time() + 3600
        except PermissionError as exc:
            with get_db() as db:
                _save_failure(db, job, rows.get(key), str(exc), final=True)
        except Exception as exc:
            # Never a path, key or address: what kind of failure it was.
            reason = str(exc) if isinstance(exc, OSError) else type(exc).__name__
            print(f"[warn] Could not measure how loud an audio file is: {reason[:120]}")
            with get_db() as db:
                _save_failure(db, job, rows.get(key), reason)
        return None
    return soonest


async def run() -> None:
    """The worker: measures what is missing (at startup that covers existing books and restarts), then waits to be
    woken. Never raises; cancelled and stopped at shutdown. Does nothing when LOUDNESS_SCAN is 0."""
    global _wake, _loop
    if not LOUDNESS_SCAN:
        return
    _stop.clear()
    _wake, _loop = asyncio.Event(), asyncio.get_running_loop()
    await asyncio.to_thread(clean_leftovers)
    deferred: dict[tuple[str, int], float] = {}
    try:
        while not _stop.is_set():
            _wake.clear()  # before looking, so a wake-up during the work is not lost
            try:
                wait = await measure_next(deferred)
            except sqlite3.OperationalError as exc:
                print(f"[warn] Loudness worker could not read the database: {exc}")
                wait = RETRY_SECONDS
            except Exception as exc:
                print(f"[warn] Loudness worker problem: {type(exc).__name__}")
                wait = RETRY_SECONDS
            if wait is None:
                await asyncio.sleep(PAUSE_SECONDS)
                continue
            try:
                await asyncio.wait_for(_wake.wait(), timeout=max(1.0, wait))
            except asyncio.TimeoutError:
                pass
    finally:
        _wake = _loop = None
        clean_leftovers()


def stop() -> None:
    """Tells a running measurement to give up (the task itself is cancelled by the caller)."""
    _stop.set()
