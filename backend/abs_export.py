"""Export an Audiobookshelf card as a .7z that looks like an uploaded card archive.

The archive has the layout `archives.py` reads (card.txt, tracks.txt, manifest.json, playlist.json,
audio_files/, images/), so the file imports back through the normal upload path.

An export is a background job (one thread per job): the audio is downloaded server-side from Audiobookshelf
with the source's key, optionally split by chapter and converted with ffmpeg, then packed with bsdtar.
The key stays inside `abs_source_client.open_file`; it is never written to a file, a log or an error.

Modes:
- `tracks`: one .m4a per track as Lantern shows it (one per chapter when the card uses chapter tracks).
- `files`: the original Audiobookshelf files as they are, one track per file.
"""
from __future__ import annotations

import hashlib
import io
import json
import re
import shutil
import sqlite3
import subprocess
import threading
import time
import unicodedata
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from PIL import Image

from . import abs_cards, icon_store
from . import abs_source_client as remote
from . import abs_sources as sources
from .abs_source_client import AbsError
from .chapters import chapterize
from .config import DATA_DIR
from .db import get_db

EXPORT_DIR = DATA_DIR / "abs_export"
KEEP_SECONDS = 24 * 3600
MODES = ("tracks", "files")
# Used when the card has no category, so the file name still follows "<category> - <Title>[<CardID>] (<date>).7z".
DEFAULT_CATEGORY = "audiobooks"
MARGIN_BYTES = 50 * 1024 * 1024
# When Audiobookshelf does not report a file size: about 128 kbit/s.
BYTES_PER_SECOND = 16_000
AAC_BITRATE = "128k"

_MIME_EXT = {
    "audio/mp4": ".m4a",
    "audio/x-m4a": ".m4a",
    "audio/m4a": ".m4a",
    "audio/x-m4b": ".m4a",
    "audio/aac": ".aac",
    "audio/mpeg": ".mp3",
    "audio/mp3": ".mp3",
    "audio/ogg": ".ogg",
    "audio/opus": ".opus",
    "audio/flac": ".flac",
    "audio/x-flac": ".flac",
    "audio/wav": ".wav",
    "audio/x-wav": ".wav",
}
_FORMAT_EXT = {"mp3": ".mp3", "ogg": ".ogg", "flac": ".flac", "wav": ".wav", "aac": ".aac", "mov,mp4,m4a,3gp,3g2,mj2": ".m4a"}

JOBS: dict[str, "Job"] = {}
JOBS_LOCK = threading.Lock()


class ExportError(Exception):
    """A problem worded for the admin. Never holds a key or a server address."""


class Cancelled(Exception):
    pass


class Job:
    def __init__(self, slug: str, mode: str) -> None:
        self.id = uuid.uuid4().hex
        self.slug = slug
        self.mode = mode
        self.status = "queued"
        self.progress = 0.0
        self.step = "Waiting to start"
        self.error: str | None = None
        self.file_name: str | None = None
        self.path: Path | None = None
        self.size: int | None = None
        self.finished_at: float | None = None
        self.cancel = threading.Event()
        self.proc: subprocess.Popen | None = None

    @property
    def active(self) -> bool:
        return self.status in ("queued", "running")

    def dir(self) -> Path:
        return EXPORT_DIR / self.id

    def public(self) -> dict[str, Any]:
        out: dict[str, Any] = {"jobId": self.id, "status": self.status, "progress": round(self.progress, 4), "step": self.step}
        if self.error:
            out["error"] = self.error
        if self.status == "done":
            out["fileName"] = self.file_name
            out["size"] = self.size
        return out


# ---------------------------------------------------------------------------
# Names
# ---------------------------------------------------------------------------

_BAD_NAME_CHARS = re.compile(r'[\x00-\x1f\x7f/\\:*?"<>|]+')


def sanitize_name(text: str, fallback: str = "Untitled", limit: int = 100) -> str:
    """Safe as one path part on every system: no separators or reserved characters, no leading dots."""
    text = unicodedata.normalize("NFC", text or "")
    text = _BAD_NAME_CHARS.sub(" ", text)
    text = " ".join(text.split()).strip(" .")
    text = text[:limit].strip(" .")
    return text or fallback


def track_number(num: int, total: int) -> str:
    """A track's number as it starts its audio file's name, padded so the files sort in track order."""
    return str(num).zfill(3 if total >= 100 else 2)


def archive_file_name(category: str, title: str, card_id: str, when: datetime | None = None) -> str:
    when = when or datetime.now()
    return f"{sanitize_name(category, DEFAULT_CATEGORY, 40)} - {sanitize_name(title)}[{sanitize_name(card_id, 'card', 40)}] ({when:%Y-%m-%d}).7z"


def one_line(text: str) -> str:
    return " ".join((text or "").split())


def iso_time(epoch: float) -> str:
    return datetime.fromtimestamp(epoch, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.") + f"{int(epoch * 1000) % 1000:03d}Z"


# ---------------------------------------------------------------------------
# Hooks and tools
# ---------------------------------------------------------------------------


def ffmpeg_available() -> bool:
    return bool(shutil.which("ffmpeg") and shutil.which("ffprobe"))


def probe(path: Path) -> dict[str, Any]:
    """{codec, format, duration} of the first audio stream. Empty when ffprobe is missing or cannot read it."""
    if not shutil.which("ffprobe"):
        return {}
    try:
        res = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=codec_name:format=format_name,duration",
             "-of", "json", str(path)],
            capture_output=True, text=True, timeout=120,
        )
        data = json.loads(res.stdout or "{}")
    except (OSError, ValueError, subprocess.SubprocessError):
        return {}
    streams = data.get("streams") or [{}]
    fmt = data.get("format") or {}
    try:
        duration = float(fmt.get("duration") or 0)
    except (TypeError, ValueError):
        duration = 0.0
    return {"codec": streams[0].get("codec_name") or "", "format": fmt.get("format_name") or "", "duration": duration}


def file_ext(stored: dict[str, Any], path: Path) -> str:
    kind = (stored.get("mimeType") or "").split(";")[0].strip().lower()
    if kind in _MIME_EXT:
        return _MIME_EXT[kind]
    return _FORMAT_EXT.get(probe(path).get("format", ""), ".m4a")


# ---------------------------------------------------------------------------
# Jobs
# ---------------------------------------------------------------------------


def cleanup(now: float | None = None) -> None:
    """Delete finished exports older than 24 hours, and folders no job knows about (left by a restart).

    Runs under the jobs lock, so a job being started (its folder is made after it is listed) is never mistaken for an orphan."""
    now = now or time.time()
    with JOBS_LOCK:
        for jid, job in list(JOBS.items()):
            if not job.active and job.finished_at and now - job.finished_at > KEEP_SECONDS:
                shutil.rmtree(job.dir(), ignore_errors=True)
                del JOBS[jid]
        if EXPORT_DIR.is_dir():
            for entry in EXPORT_DIR.iterdir():
                if entry.name not in JOBS:
                    shutil.rmtree(entry, ignore_errors=True) if entry.is_dir() else entry.unlink(missing_ok=True)


def get_job(job_id: str) -> Job | None:
    cleanup()
    with JOBS_LOCK:
        return JOBS.get(job_id)


def latest_job(slug: str) -> Job | None:
    """The newest export of a card (running, or finished and not yet expired), so a closed dialog can pick it up again."""
    cleanup()
    with JOBS_LOCK:
        mine = [j for j in JOBS.values() if j.slug == slug]
    return mine[-1] if mine else None


def estimate_bytes(stored: list[dict[str, Any]], mode: str) -> int:
    total = sum(int(t.get("size") or 0) or int(float(t.get("duration") or 0) * BYTES_PER_SECOND) for t in stored)
    # Downloads, converted copies and the archive itself.
    return total * (2 if mode == "files" else 3) + MARGIN_BYTES


def start_export(slug: str, mode: str) -> Job:
    """Queue an export. Raises KeyError (no such card), ValueError (bad mode), ExportError (cannot start),
    FileExistsError (this card already has one running)."""
    if mode not in MODES:
        raise ValueError("Unknown mode")
    with get_db() as db:
        row = abs_cards.get_row(db, slug)
        if not row:
            raise KeyError(slug)
        stored = json.loads(row["tracks"] or "[]")
    if mode == "tracks" and not ffmpeg_available():
        raise ExportError("ffmpeg is not installed on this server")
    cleanup()
    with JOBS_LOCK:
        if any(j.slug == slug and j.active for j in JOBS.values()):
            raise FileExistsError(slug)
        # A new export of this card replaces the earlier ones.
        for jid, old in list(JOBS.items()):
            if old.slug == slug:
                shutil.rmtree(old.dir(), ignore_errors=True)
                del JOBS[jid]
        EXPORT_DIR.mkdir(parents=True, exist_ok=True)
        free = shutil.disk_usage(EXPORT_DIR).free
        if free < estimate_bytes(stored, mode):
            raise ExportError("Not enough free disk space for this export")
        job = Job(slug, mode)
        JOBS[job.id] = job
    threading.Thread(target=_run, args=(job,), name=f"abs-export-{job.id[:8]}", daemon=True).start()
    return job


def cancel_job(job: Job) -> None:
    if not job.active:
        return
    job.cancel.set()
    proc = job.proc
    if proc and proc.poll() is None:
        try:
            proc.kill()
        except OSError:
            pass
    with JOBS_LOCK:
        if job.status == "queued":
            job.status = "cancelled"
            job.step = "Canceled"
            job.finished_at = time.time()


def _check(job: Job) -> None:
    if job.cancel.is_set():
        raise Cancelled()


def _set(job: Job, progress: float, step: str) -> None:
    job.progress = max(0.0, min(1.0, progress))
    job.step = step


def _run(job: Job) -> None:
    with JOBS_LOCK:
        if job.status == "cancelled":
            return
        job.status = "running"
    work = job.dir()
    secret = ""
    try:
        work.mkdir(parents=True, exist_ok=True)
        with get_db() as db:
            row = abs_cards.get_row(db, job.slug)
            if not row:
                raise ExportError("Card not found")
            source = sources.get(db, row["source_id"])
            if not source:
                raise ExportError("Audiobookshelf server not found")
            secret = source["api_key"] or ""
            archive = build_archive(job, db, row, source, work)
        job.path = archive
        job.file_name = archive.name
        job.size = archive.stat().st_size
        _set(job, 1.0, "Done")
        with JOBS_LOCK:
            job.status = "done"
    except Cancelled:
        with JOBS_LOCK:
            job.status = "cancelled"
        job.step = "Canceled"
        _discard(job, work)
    except Exception as exc:
        text = str(exc) if isinstance(exc, (ExportError, AbsError)) else "The export failed"
        if not isinstance(exc, (ExportError, AbsError)):
            print(f"[warn] Audiobookshelf export {job.id[:8]} failed: {type(exc).__name__}")
        if secret:
            text = text.replace(secret, "***")
        with JOBS_LOCK:
            job.status = "error"
        job.error = text
        job.step = "Failed"
        _discard(job, work)
    finally:
        job.proc = None
        job.finished_at = time.time()


def _discard(job: Job, work: Path) -> None:
    shutil.rmtree(work, ignore_errors=True)
    job.path = None
    job.size = None


# ---------------------------------------------------------------------------
# Building the archive
# ---------------------------------------------------------------------------


def _download(job: Job, source: sqlite3.Row, item_id: str, stored: dict[str, Any], dest: Path, base: float, span: float, label: str) -> None:
    """One audio file from Audiobookshelf into `dest`, reporting progress inside [base, base + span]."""
    try:
        client, res = remote.open_file(source["base_url"], source["api_key"], item_id, stored["ino"], None)
    except AbsError:
        raise ExportError("The audio server could not be reached") from None
    try:
        if res.status_code != 200:
            raise ExportError("The audio server did not give a file" if res.status_code != 404 else "An audio file was not found on the audio server")
        total = int(res.headers.get("content-length") or stored.get("size") or 0)
        done = 0
        with dest.open("wb") as out:
            for chunk in res.iter_raw(65536):
                _check(job)
                out.write(chunk)
                done += len(chunk)
                if total:
                    _set(job, base + span * min(1.0, done / total), label)
    except ExportError:
        raise
    except Exception as exc:
        if isinstance(exc, Cancelled):
            raise
        raise ExportError("The audio download was interrupted") from None
    finally:
        res.close()
        client.close()


def _ffmpeg(job: Job, args: list[str]) -> None:
    proc = subprocess.Popen(["ffmpeg", "-nostdin", "-v", "error", "-y", *args], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    job.proc = proc
    try:
        while proc.poll() is None:
            if job.cancel.is_set():
                proc.kill()
                proc.wait()
                raise Cancelled()
            time.sleep(0.05)
    finally:
        job.proc = None
    if proc.returncode != 0:
        raise ExportError("ffmpeg could not convert an audio file")


def _to_m4a(job: Job, src: Path, dest: Path, start: float | None = None, end: float | None = None) -> None:
    """src -> dest (.m4a), a part of it when start/end are given. AAC is copied, anything else is encoded."""
    codec = probe(src).get("codec")
    audio = ["-c:a", "copy"] if codec == "aac" else ["-c:a", "aac", "-b:a", AAC_BITRATE]
    cut = []
    if start is not None:
        cut += ["-ss", f"{start:.3f}"]
    if end is not None:
        cut += ["-to", f"{end:.3f}"]
    # Chapter marks, cover pictures and tags of the whole file do not belong to one track.
    _ffmpeg(job, [*cut, "-i", str(src), "-map", "0:a:0", "-vn", "-map_chapters", "-1", "-map_metadata", "-1", *audio, "-f", "ipod", str(dest)])


def _png_cover(slug: str, cover_name: str | None) -> bytes | None:
    if not cover_name:
        return None
    path = abs_cards.CACHE_DIR / slug / cover_name
    try:
        with Image.open(path) as img:
            img.load()
            out = io.BytesIO()
            img.convert("RGBA" if img.mode in ("RGBA", "LA", "P") else "RGB").save(out, "PNG")
            return out.getvalue()
    except Exception:  # a broken or oversized picture (Pillow's decompression bomb error too) just means no cover
        return None


# The text files of a card archive. abs_card_files builds the same ones on request for the card page, so both use these.


def card_txt(row: sqlite3.Row) -> str:
    return (
        f"Title:: {one_line(row['title'])}\nAuthor:: {one_line(row['author'])}\nCardID:: {row['card_id']}\nCategory:: {one_line(row['category'])}\n"
        f"Description:: {one_line(row['description'])}\nLanguages:: {one_line(row['language'])}\nVersion:: 1\n"
        f"CreatedAt:: {iso_time(row['created_at'])}\nUpdatedAt:: {iso_time(row['updated_at'])}\n"
    )


def tracks_txt(tracks: list[tuple[int, str, float]]) -> str:
    """tracks: (number, title, duration seconds), one block each."""
    return "\n".join(f"TrackNumber:: {num}\nTitle:: {one_line(name)}\nDuration:: {duration:.6f}\n" for num, name, duration in tracks)


def playlist_json(row: sqlite3.Row) -> str:
    playlist = {
        "cardId": row["card_id"],
        "title": one_line(row["title"]),
        "metadata": {"author": one_line(row["author"]), "category": one_line(row["category"])},
        "content": {"chapters": []},
    }
    return json.dumps(playlist, indent=2, ensure_ascii=False) + "\n"


def manifest_json(card_id: str, files: dict[str, dict[str, Any]]) -> str:
    return json.dumps({"version": 1, "cardId": card_id, "files": files}, indent=2, ensure_ascii=False) + "\n"


def _sha(path: Path) -> dict[str, Any]:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return {"sha256": h.hexdigest(), "bytes": path.stat().st_size}


def build_archive(job: Job, db: sqlite3.Connection, row: sqlite3.Row, source: sqlite3.Row, work: Path) -> Path:
    stored = json.loads(row["tracks"] or "[]")
    if not stored:
        raise ExportError("The card has no audio files")
    title = row["title"]
    # Never starts with "-": the folder name is also an argument of bsdtar and 7z.
    root = work / "pack" / (sanitize_name(title).lstrip("-. ") or "Untitled")
    audio_dir = root / "audio_files"
    images_dir = root / "images"
    audio_dir.mkdir(parents=True)
    images_dir.mkdir()
    raw = work / "raw"
    raw.mkdir()

    # (number, title, file in audio_files, duration)
    out_tracks: list[tuple[int, str, Path, float]] = []

    def add(num: int, total: int, name: str, ext: str) -> Path:
        return audio_dir / f"{track_number(num, total)} - {sanitize_name(name, f'Track {num}')}{ext}"

    if job.mode == "files":
        n = len(stored)
        for i, t in enumerate(stored):
            _check(job)
            num = i + 1
            name = t.get("title") or f"Track {num}"
            tmp = raw / f"{num}.src"
            _download(job, source, row["item_id"], t, tmp, 0.9 * i / n, 0.9 / n, f"Downloading {num} of {n}")
            dest = add(num, n, name, file_ext(t, tmp))
            tmp.replace(dest)
            out_tracks.append((num, one_line(name), dest, float(t.get("duration") or 0)))
    else:
        card = chapterize(abs_cards.card_dict(row))
        if card.get("chapterTracks"):
            t = stored[0]
            src = raw / "book.src"
            _download(job, source, row["item_id"], t, src, 0, 0.3, "Downloading the book")
            n = len(card["tracks"])
            for i, ct in enumerate(card["tracks"]):
                _check(job)
                num = ct["num"]
                _set(job, 0.3 + 0.6 * i / n, f"Converting chapter {num} of {n}")
                dest = add(num, n, ct["title"], ".m4a")
                _to_m4a(job, src, dest, ct["startSec"], ct["endSec"])
                out_tracks.append((num, one_line(ct["title"]), dest, ct["duration"]))
            src.unlink(missing_ok=True)
        else:
            n = len(stored)
            for i, t in enumerate(stored):
                _check(job)
                num = i + 1
                name = t.get("title") or f"Track {num}"
                tmp = raw / f"{num}.src"
                _download(job, source, row["item_id"], t, tmp, 0.9 * i / n, 0.6 / n, f"Downloading {num} of {n}")
                _set(job, 0.9 * i / n + 0.6 / n, f"Converting {num} of {n}")
                dest = add(num, n, name, ".m4a")
                _to_m4a(job, tmp, dest)
                tmp.unlink(missing_ok=True)
                out_tracks.append((num, one_line(name), dest, float(t.get("duration") or 0)))

    _check(job)
    _set(job, 0.9, "Writing the archive")
    durations = {}
    for num, _name, path, known in out_tracks:
        durations[num] = probe(path).get("duration") or known

    # card.txt ... playlist.json, written the way an uploaded card has them.
    card_id = row["card_id"]
    category = one_line(row["category"])
    (root / "card.txt").write_text(card_txt(row), encoding="utf-8")
    (root / "tracks.txt").write_text(tracks_txt([(num, name, durations[num]) for num, name, _p, _d in out_tracks]), encoding="utf-8")
    (root / "playlist.json").write_text(playlist_json(row), encoding="utf-8")

    cover = _png_cover(job.slug, row["cover_path"])
    if cover:
        (images_dir / "cover_image.png").write_bytes(cover)
    # Icons are keyed by the displayed track number. Chapter tracks are exactly that list; a one-file-per-track
    # export only matches it when the file count is the displayed count.
    chapters = json.loads(row["chapters"] or "[]")
    icons_apply = job.mode == "tracks" or len(stored) == abs_cards.displayed_count(stored, chapters)
    for num, _name, _p, _d in out_tracks:
        icon = abs_cards.track_icon_bytes(db, job.slug, num) if icons_apply else icon_store.number_icon_bytes(num)
        if icon:
            (images_dir / f"{num}.png").write_bytes(icon)
    if not any(images_dir.iterdir()):
        images_dir.rmdir()

    files = {p.relative_to(root).as_posix(): _sha(p) for p in sorted(root.rglob("*")) if p.is_file()}
    (root / "manifest.json").write_text(manifest_json(card_id, files), encoding="utf-8")

    _check(job)
    out = job.dir() / archive_file_name(category or DEFAULT_CATEGORY, title, card_id)
    pack_7z(job, root, out)
    shutil.rmtree(raw, ignore_errors=True)
    shutil.rmtree(work / "pack", ignore_errors=True)
    return out


def pack_7z(job: Job, root: Path, out: Path) -> None:
    """Pack `root` (a folder) into `out` so the folder is the archive's one top level entry."""
    attempts = [
        # Audio is compressed already: store it, so a long book packs in seconds.
        ["bsdtar", "--format", "7zip", "--options", "7zip:compression=copy", "-cf", str(out), "-C", str(root.parent), "--", root.name],
        ["bsdtar", "--format", "7zip", "-cf", str(out), "-C", str(root.parent), "--", root.name],
        ["7z", "a", "-bd", "-y", str(out), "--", root.name],
    ]
    for cmd in attempts:
        if not shutil.which(cmd[0]):
            continue
        out.unlink(missing_ok=True)
        try:
            proc = subprocess.Popen(cmd, cwd=root.parent if cmd[0] == "7z" else None, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except OSError:
            continue
        job.proc = proc
        while proc.poll() is None:
            if job.cancel.is_set():
                proc.kill()
                proc.wait()
                job.proc = None
                raise Cancelled()
            time.sleep(0.05)
        job.proc = None
        if proc.returncode == 0 and out.is_file() and out.stat().st_size > 0:
            return
    out.unlink(missing_ok=True)
    raise ExportError("The archive could not be written")
