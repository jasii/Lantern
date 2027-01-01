"""Chapter files for cast devices.

A cast device plays a whole URL and cannot play a slice of a file, so a book that is one big file with chapters
(see chapters.py) gets one small file per chapter. Each is cut with ffmpeg `-c copy`: the audio is never re-encoded,
and when the copy fails the caller gets an error, never the whole file. The cuts live in the audio cache next to the
unpacked tracks (size-limited, evicted and expired like them). One cut runs per source file at a time, each with a
timeout, written to a temporary name and renamed when complete.

An Audiobookshelf book has no local file: its audio is fetched once into the same cache, with a size cap, through the
same client the streaming proxy uses.
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
from pathlib import Path
from typing import Callable

from . import abs_cards, archives
from . import abs_source_client as remote
from . import abs_sources as sources
from .abs_source_client import AbsError
from .cast import cut_extension
from .config import CAST_REMOTE_MAX_BYTES, FFMPEG_AUDIO_FORMATS
from .db import get_db

CUT_TIMEOUT_SECONDS = 600


class CutError(Exception):
    """A chapter could not be prepared. The message is for the log, never for a client."""


def cut_path(slug: str, file_track: int, start: float, end: float, source_name: str) -> Path:
    """Where the cut for this chapter lives. The name carries the marks, so changed marks never reuse an old cut."""
    ext = cut_extension(source_name)
    return archives.AUDIO_TMP_DIR / slug / f"cast-{file_track}-{round(start * 1000)}-{round(end * 1000)}{ext}"


def ffmpeg_args(src: Path, dest: Path, start: float, end: float) -> list[str]:
    args = [
        "ffmpeg", "-nostdin", "-v", "error", "-y",
        "-format_whitelist", FFMPEG_AUDIO_FORMATS, "-ss", f"{start:.3f}", "-i", str(src), "-t", f"{end - start:.3f}",
        "-map", "0:a:0", "-vn", "-c", "copy", "-map_chapters", "-1", "-map_metadata", "-1",
    ]
    if dest.suffix.lower() == ".m4a":
        args += ["-movflags", "+faststart"]
    return [*args, str(dest)]


def _run_ffmpeg(args: list[str]) -> None:
    if not shutil.which("ffmpeg"):
        raise CutError("ffmpeg is not installed")
    try:
        done = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=CUT_TIMEOUT_SECONDS)
    except subprocess.TimeoutExpired:
        raise CutError("ffmpeg took too long") from None
    except OSError as exc:
        raise CutError(f"ffmpeg could not start: {exc}") from None
    if done.returncode != 0:
        raise CutError("ffmpeg could not copy the chapter: " + done.stderr.decode("utf-8", "replace")[-300:])


def chapter_file(
    slug: str,
    file_track: int,
    start: float,
    end: float,
    source_name: str,
    get_source: Callable[[], Path | None],
) -> Path:
    """The cut file for one chapter, made when it is not in the cache yet. Raises CutError."""
    if not 0 <= start < end:
        raise CutError("bad chapter marks")
    dest = cut_path(slug, file_track, start, end, source_name)
    with archives.get_audio_lock(f"cast-cut:{slug}:{file_track}"):
        if dest.is_file() and dest.stat().st_size > 0:
            os.utime(dest, None)
            return dest
        src = get_source()
        if not src or not src.is_file():
            raise CutError("the audio file is not available")
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.with_name(f"_tmp_{dest.name}")
        try:
            _run_ffmpeg(ffmpeg_args(src, tmp, start, end))
            if not tmp.is_file() or tmp.stat().st_size == 0:
                raise CutError("ffmpeg made an empty file")
            os.utime(tmp, None)
            tmp.replace(dest)
        finally:
            tmp.unlink(missing_ok=True)
        archives.evict_audio_cache_if_needed()
    return dest


def remote_source(slug: str, file_track: int) -> Path | None:
    """An Audiobookshelf book's audio file in the cache, fetched when it is not there. None when it can't be had.

    Fetching stops, and nothing is kept, if the file is larger than the cap.
    """
    with get_db() as db:
        row = abs_cards.get_row(db, slug)
        source = sources.get(db, row["source_id"]) if row else None
    if not row or not source:
        return None
    stored = json.loads(row["tracks"] or "[]")
    if not 1 <= file_track <= len(stored):
        return None
    track = stored[file_track - 1]
    ext = abs_cards._ext(track)
    dest = archives.AUDIO_TMP_DIR / slug / f"src-{file_track}{ext}"
    # One fetch per file at a time, so two chapters asked for together share one download.
    with archives.get_audio_lock(f"cast-src:{slug}:{file_track}"):
        return _fetch_remote(source, row, track, dest)


def _fetch_remote(source, row, track, dest: Path) -> Path | None:
    if dest.is_file() and dest.stat().st_size > 0:
        os.utime(dest, None)
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(f"_tmp_{dest.name}")
    try:
        client, res = remote.open_file(source["base_url"], source["api_key"], row["item_id"], track["ino"], None)
    except AbsError:
        return None
    try:
        if res.status_code != 200:
            return None
        declared = res.headers.get("content-length", "")
        if declared.isdigit() and int(declared) > CAST_REMOTE_MAX_BYTES:
            return None
        total = 0
        try:
            with tmp.open("wb") as out:
                for chunk in res.iter_raw(65536):
                    total += len(chunk)
                    if total > CAST_REMOTE_MAX_BYTES:
                        return None
                    out.write(chunk)
        except Exception:
            return None
        if total == 0:
            return None
        tmp.replace(dest)
        archives.evict_audio_cache_if_needed()
        return dest
    finally:
        res.close()
        client.close()
        tmp.unlink(missing_ok=True)
