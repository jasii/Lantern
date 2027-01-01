"""Audio preparation for cards made from uploaded audio: probe, chapters, split plan, MP3 encoding, cover extraction.

Everything runs ffmpeg / ffprobe as a subprocess with an argument list (never a shell) and a timeout. File paths are
made absolute first, so a name can never be read as an option. Problems raise AudioPrepError with a message worded for
the admin: it never holds a path or the tool's own output (that is printed to the server log instead).
"""
from __future__ import annotations

import json
import math
import shutil
import subprocess
import time
from pathlib import Path
from typing import Any, Callable

PROBE_TIMEOUT = 60
COVER_TIMEOUT = 60
# A split part (or a whole track) longer than this is cut into equal parts when chapters are split.
MAX_TRACK_SECONDS = 30 * 60
MP3_BITRATE = "96k"
CLIP_TIMEOUT = 120
MAX_COVER_BYTES = 10 * 1024 * 1024
# A chapter shorter than this is not a real chapter (a stray mark); it is dropped from the plan.
MIN_CHAPTER_SECONDS = 1.0
# Finding pauses: what counts as silence, and how long a pause has to be for each of the three choices.
SILENCE_NOISE = "-35dB"
SILENCE_MIN_SECONDS = 0.6
PAUSE_LEVELS = {"low": 3.0, "medium": 2.0, "high": 1.2}
MIN_PIECE_SECONDS = 30.0
MAX_PIECES = 200
# What ffprobe reports for audio that is locked to an account or a device.
PROTECTED_CODECS = {"drms", "drmi", "aavd", "enca"}
# Uploads are untrusted: only real audio containers are opened (no playlists or other formats that name other files or
# addresses), and only local files are read.
INPUT_LIMITS = ["-protocol_whitelist", "file,pipe", "-format_whitelist", "mp3,mov,aac,ogg,flac,wav,matroska,webm"]


class AudioPrepError(Exception):
    """A problem worded for the admin."""


class ProtectedAudio(AudioPrepError):
    """The audio is copy-protected."""


class Cancelled(Exception):
    """The caller asked to stop."""


def available() -> bool:
    return bool(shutil.which("ffmpeg") and shutil.which("ffprobe"))


def _need_tools() -> None:
    if not available():
        raise AudioPrepError("Audio tools (ffmpeg) are not installed on the server")


def _abs(path: Path | str) -> str:
    return str(Path(path).resolve())


def _log_tail(what: str, err: bytes | str | None) -> None:
    text = err.decode("utf-8", "replace") if isinstance(err, bytes) else (err or "")
    tail = " ".join(text.split())[-300:]
    print(f"[warn] {what} failed: {tail}")


def _run(args: list[str], timeout: float, cancel: Callable[[], bool] | None = None, what: str = "ffmpeg") -> bytes:
    """Runs a tool, returns its stdout. Polls `cancel` and kills the process when it says so or the timeout passes."""
    try:
        proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except OSError:
        raise AudioPrepError("Audio tools (ffmpeg) are not installed on the server") from None
    started = time.monotonic()
    try:
        while True:
            try:
                out, err = proc.communicate(timeout=0.2)
                break
            except subprocess.TimeoutExpired:
                if cancel and cancel():
                    proc.kill()
                    proc.communicate()
                    raise Cancelled() from None
                if time.monotonic() - started > timeout:
                    proc.kill()
                    proc.communicate()
                    raise AudioPrepError("An audio file took too long to process") from None
    except BaseException:
        if proc.poll() is None:
            proc.kill()
            proc.communicate()
        raise
    if proc.returncode != 0:
        _log_tail(what, err)
        raise AudioPrepError("An audio file could not be read or converted")
    return out


def _float(value: Any) -> float:
    try:
        number = float(value)
    except (TypeError, ValueError):
        return 0.0
    return number if math.isfinite(number) and number > 0 else 0.0


def probe(path: Path | str) -> dict[str, Any]:
    """{duration, codec, bitRate, format, title, tags, chapters:[{title,start,end}], hasCover} for an audio file.

    `tags` are the file's own tags with lower-case names. Raises AudioPrepError when the file is not audio ffprobe can
    read, ProtectedAudio when it is copy-protected."""
    _need_tools()
    out = _run(
        ["ffprobe", "-v", "error", *INPUT_LIMITS, "-show_format", "-show_streams", "-show_chapters", "-of", "json", _abs(path)],
        PROBE_TIMEOUT,
        what="ffprobe",
    )
    try:
        data = json.loads(out or b"{}")
    except ValueError:
        raise AudioPrepError("That file is not audio") from None
    streams = data.get("streams") or []
    audio = next((s for s in streams if s.get("codec_type") == "audio"), None)
    if not audio:
        raise AudioPrepError("That file is not audio")
    if any(str(audio.get(key) or "").lower() in PROTECTED_CODECS for key in ("codec_name", "codec_tag_string")):
        raise ProtectedAudio("That audio is copy-protected")
    fmt = data.get("format") or {}
    duration = _float(fmt.get("duration")) or _float(audio.get("duration"))
    if not duration:
        raise AudioPrepError("That audio file has no length")
    cover = any(s.get("codec_type") == "video" and (s.get("disposition") or {}).get("attached_pic") for s in streams)
    return {
        "duration": duration,
        "codec": audio.get("codec_name") or "",
        "bitRate": _float(audio.get("bit_rate")) or _float(fmt.get("bit_rate")) or 0,
        "format": fmt.get("format_name") or "",
        "title": " ".join(str((fmt.get("tags") or {}).get("title") or "").split()),
        # Ogg and Opus keep their tags on the stream; the container's win where both have one.
        "tags": {
            str(k).lower(): " ".join(str(v).split())
            for tags in (audio.get("tags"), fmt.get("tags"))
            for k, v in (tags or {}).items()
        },
        "chapters": _chapters(data.get("chapters") or [], duration),
        "hasCover": cover,
    }


def _chapters(raw: list[dict[str, Any]], duration: float) -> list[dict[str, Any]]:
    marks = []
    for i, c in enumerate(raw):
        start = _float(c.get("start_time"))
        end = _float(c.get("end_time"))
        title = " ".join(str((c.get("tags") or {}).get("title") or "").split()) or f"Chapter {i + 1}"
        marks.append({"title": title, "start": start, "end": end})
    return clean_chapters(marks, duration)


def clean_chapters(marks: list[dict[str, Any]], duration: float) -> list[dict[str, Any]]:
    """Sorted marks inside the file's length, with the ones that are empty or too short dropped."""
    out = []
    for m in sorted(marks, key=lambda m: float(m.get("start") or 0)):
        start = max(0.0, float(m.get("start") or 0))
        end = min(float(m.get("end") or 0), duration)
        if end - start < MIN_CHAPTER_SECONDS:
            continue
        out.append({"title": str(m.get("title") or ""), "start": round(start, 3), "end": round(end, 3)})
    return out


def embedded_chapters(path: Path | str) -> list[dict[str, Any]]:
    return probe(path)["chapters"]


def split_plan(
    title: str,
    duration: float,
    chapters: list[dict[str, Any]],
    split_chapters: bool,
    max_seconds: float = MAX_TRACK_SECONDS,
) -> list[dict[str, Any]]:
    """The tracks one audio file becomes: [{title, start, end}] in seconds.

    Without split_chapters the file is one track as it is. With it, a file that has at least two chapters becomes one
    track per chapter (a file with fewer is one track), and then every track longer than max_seconds is cut into equal
    parts titled "<title> (1/3)"."""
    marks = clean_chapters(chapters, duration)
    if not split_chapters:
        return [{"title": title, "start": 0.0, "end": duration}]
    base = marks if len(marks) >= 2 else [{"title": title, "start": 0.0, "end": duration}]
    out = []
    for m in base:
        length = m["end"] - m["start"]
        parts = max(1, math.ceil(length / max_seconds - 1e-9)) if max_seconds > 0 else 1
        if parts == 1:
            out.append(dict(m))
            continue
        step = length / parts
        for i in range(parts):
            out.append(
                {
                    "title": f"{m['title']} ({i + 1}/{parts})",
                    "start": round(m["start"] + i * step, 3),
                    "end": round(m["end"] if i == parts - 1 else m["start"] + (i + 1) * step, 3),
                }
            )
    return out


def silences(path: Path | str, duration: float, cancel: Callable[[], bool] | None = None) -> list[tuple[float, float]]:
    """The quiet stretches of an audio file as (start, end) in seconds (ffmpeg silencedetect). A silence that runs to the
    very end has no end and is left out: nothing is cut there."""
    _need_tools()
    # silencedetect marks the frames; ametadata writes those marks to stdout, so errors stay on stderr for the log.
    filters = f"silencedetect=noise={SILENCE_NOISE}:d={SILENCE_MIN_SECONDS},ametadata=mode=print:file=-"
    args = [
        "ffmpeg", "-nostdin", "-v", "error", *INPUT_LIMITS, "-i", _abs(path),
        "-map", "0:a:0", "-vn", "-af", filters, "-f", "null", "-",
    ]
    out = _run(args, 600 + duration / 2, cancel, "ffmpeg silencedetect")
    found: list[tuple[float, float]] = []
    start: float | None = None
    for line in out.decode("utf-8", "replace").splitlines():
        key, _, value = line.strip().partition("=")
        if key == "lavfi.silence_start":
            start = _float(value)
        elif key == "lavfi.silence_end" and start is not None:
            found.append((round(start, 3), round(_float(value), 3)))
            start = None
    return found


def silences_to_marks(
    quiet: list[tuple[float, float]],
    duration: float,
    min_pause: float,
    min_piece: float = MIN_PIECE_SECONDS,
    max_pieces: int = MAX_PIECES,
) -> list[dict[str, Any]]:
    """Marks [{title, start, end}] that cut a file in the middle of each pause of at least min_pause seconds.

    A piece shorter than min_piece is joined to the one before (the first to the one after). Past max_pieces only the
    longest pauses are kept. An empty list when that leaves fewer than two pieces."""
    cuts: list[tuple[float, float]] = []  # (where, how long the pause is)
    moved = False  # the last cut has already taken in one short piece: more of them must not push it on for ever
    for start, end in sorted(quiet):
        length = end - start
        where = round((start + end) / 2, 3)
        if length < min_pause - 1e-6 or not 0 < where < duration:
            continue
        if where - (cuts[-1][0] if cuts else 0.0) >= min_piece:
            cuts.append((where, length))
            moved = False
        elif cuts and not moved:
            cuts[-1] = (where, length)
            moved = True
    if cuts and duration - cuts[-1][0] < min_piece:
        cuts.pop()
    if len(cuts) + 1 > max_pieces:
        cuts = sorted(sorted(cuts, key=lambda c: -c[1])[: max_pieces - 1])
    if not cuts:
        return []
    edges = [0.0, *(c[0] for c in cuts), round(duration, 3)]
    return [{"title": f"Part {i}", "start": a, "end": b} for i, (a, b) in enumerate(zip(edges, edges[1:]), 1)]


def to_mp3(
    path: Path | str,
    dst: Path | str,
    normalise: bool = False,
    start: float | None = None,
    end: float | None = None,
    cancel: Callable[[], bool] | None = None,
) -> None:
    """Encodes `path` (or the part from start to end) to a small MP3 at `dst`. Chapter marks, pictures and tags are not
    copied. With normalise the loudness is evened out (ffmpeg loudnorm, -16 LUFS)."""
    _need_tools()
    cut: list[str] = []
    length = 0.0
    if start is not None:
        cut += ["-ss", f"{start:.3f}"]
    if end is not None:
        cut += ["-to", f"{end:.3f}"]
        length = max(0.0, end - (start or 0.0))
    filters = ["-af", "loudnorm=I=-16:TP=-1.5:LRA=11"] if normalise else []
    args = [
        "ffmpeg", "-nostdin", "-v", "error", "-y", *cut, *INPUT_LIMITS, "-i", _abs(path),
        "-map", "0:a:0", "-vn", "-map_chapters", "-1", "-map_metadata", "-1", *filters,
        "-c:a", "libmp3lame", "-b:a", MP3_BITRATE, "-f", "mp3", _abs(dst),
    ]
    # Generous: loudnorm and encoding run far faster than real time, so this only catches a stuck process.
    _run(args, 300 + (length or 3600 * 4) / 2, cancel, "ffmpeg")
    if not Path(dst).is_file() or Path(dst).stat().st_size == 0:
        raise AudioPrepError("An audio file could not be read or converted")


def copy_mp3(path: Path | str, dst: Path | str, cancel: Callable[[], bool] | None = None) -> None:
    """The audio of an MP3 as it is, without chapter marks, pictures and tags."""
    _need_tools()
    args = [
        "ffmpeg", "-nostdin", "-v", "error", "-y", *INPUT_LIMITS, "-i", _abs(path),
        "-map", "0:a:0", "-vn", "-map_chapters", "-1", "-map_metadata", "-1", "-c:a", "copy", "-f", "mp3", _abs(dst),
    ]
    _run(args, 900, cancel, "ffmpeg")
    if not Path(dst).is_file() or Path(dst).stat().st_size == 0:
        raise AudioPrepError("An audio file could not be read or converted")


def speech_clip(path: Path | str, dst: Path | str, start: float, end: float) -> None:
    """The part from start to end as a small mono MP3 at `dst`, enough for a service to hear the words."""
    _need_tools()
    args = [
        "ffmpeg", "-nostdin", "-v", "error", "-y", "-ss", f"{start:.3f}", "-to", f"{end:.3f}", *INPUT_LIMITS, "-i", _abs(path),
        "-map", "0:a:0", "-vn", "-map_chapters", "-1", "-map_metadata", "-1", "-ac", "1", "-ar", "16000",
        "-c:a", "libmp3lame", "-b:a", "48k", "-f", "mp3", _abs(dst),
    ]
    _run(args, CLIP_TIMEOUT, what="ffmpeg clip")
    if not Path(dst).is_file() or Path(dst).stat().st_size == 0:
        raise AudioPrepError("An audio file could not be read or converted")


def extract_cover(path: Path | str) -> bytes | None:
    """The picture embedded in an audio file (PNG bytes), or None when there is none or it can't be read."""
    if not available():
        return None
    try:
        out = _run(
            ["ffmpeg", "-nostdin", "-v", "error", "-max_pixels", "50000000", *INPUT_LIMITS, "-i", _abs(path), "-map", "0:v:0", "-an", "-frames:v", "1", "-c:v", "png", "-f", "image2pipe", "-"],
            COVER_TIMEOUT,
            what="ffmpeg cover",
        )
    except AudioPrepError:
        return None
    return out if out and len(out) <= MAX_COVER_BYTES else None
