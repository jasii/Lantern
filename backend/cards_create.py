"""Making a card from uploaded audio: drafts (the uploaded files, kept for a day) and the background job that builds the card.

The card is written exactly like an uploaded card: a .7z archive in the archives folder (card.txt, tracks.txt, playlist.json,
manifest.json, audio_files/*.mp3, images/cover_image.jpg and images/N.png icons), indexed with index_single_archive, so it plays,
shares, downloads and edits like any other archive card. Audiobookshelf cards cannot hold local audio, so they are not used.

The job is a row of abs_import_jobs with kind 'create' (see abs_import.py), so the jobs list, progress and cancel are the ones of
the Audiobookshelf import. Audio files are data: they are only handed to ffprobe / ffmpeg (audio_prep.py) and file names from an
upload are never used as paths.
"""
from __future__ import annotations

import asyncio
import io
import json
import os
import queue
import re
import secrets
import shutil
import sqlite3
import threading
import time
import unicodedata
import uuid
import zipfile
from pathlib import Path
from typing import Any, Callable

from PIL import Image, ImageDraw, ImageFont

from . import abs_import, archives, audio_prep
from . import db as dbmod
from .abs_export import archive_file_name, iso_time, manifest_json, one_line, pack_7z, playlist_json, sanitize_name, track_number, tracks_txt, _sha
from .artwork import CARD_SIZE, UploadError, clean_upload, compose_upload_art
from .db import get_db, log_activity
from .icon_store import NUMBER_ICON_MAX, icon_path, number_icon_bytes

AUDIO_EXTENSIONS = {".mp3", ".m4a", ".m4b", ".aac", ".ogg", ".opus", ".flac", ".wav"}
MAX_FILE_BYTES = 2 * 1024 ** 3
MAX_DRAFT_BYTES = 4 * 1024 ** 3
MAX_DRAFT_FILES = 300
MAX_CARD_TRACKS = 500
# Families' uploads: a small file can claim hours of audio, and every hour is about 40 MB of MP3.
MAX_FAMILY_SECONDS = 100 * 3600
DRAFT_TTL_SECONDS = 24 * 3600
DRAFT_ID = re.compile(r"[0-9a-f]{16}")
TRACK_TITLE_MAX = 200
# How far a piece's start and end may be from a planned track's and still mean it.
PIECE_TOLERANCE = 0.05
# The highest bit rate of an MP3 that a copied card keeps as it is.
COPY_MAX_BIT_RATE = 128_000
# A title that is only one of these words and a number names nothing (compared without accents).
_NUMBERED = re.compile(r"[\W_]*(?:part|chapter|track|section|teil|kapitel|chapitre|partie|piste|capitulo|parte|pista)[\W_]*\d+[\W_]*")
# Audio that is locked to an account or a device; it cannot be converted.
PROTECTED_EXTENSIONS = {".aax", ".aaxc", ".aa", ".m4p"}
MIN_MARKS, MAX_MARKS = 2, 500
MAX_SEPARATE_TRACKS = 50
CARD_ID_PREFIX = "lnt"
CARD_ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

COVER_SOURCES = ("upload", "embedded", "ai", "generated", "none")

_lock = threading.RLock()


class DraftError(Exception):
    """A problem worded for the admin, with the HTTP status the route answers with."""

    def __init__(self, message: str, status: int = 400) -> None:
        super().__init__(message)
        self.status = status


# ---------------------------------------------------------------------------
# Drafts
# ---------------------------------------------------------------------------


def drafts_dir() -> Path:
    return dbmod.DATA_DIR / "card_drafts"


def draft_dir(draft_id: str) -> Path:
    if not DRAFT_ID.fullmatch(draft_id or ""):
        raise DraftError("Draft not found", 404)
    return drafts_dir() / draft_id


def _meta_path(draft_id: str) -> Path:
    return draft_dir(draft_id) / "draft.json"


def load_draft(draft_id: str) -> dict[str, Any]:
    try:
        return json.loads(_meta_path(draft_id).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        raise DraftError("Draft not found", 404) from None


def _save_draft(meta: dict[str, Any]) -> None:
    meta["updated"] = time.time()
    path = _meta_path(meta["id"])
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(meta), encoding="utf-8")
    tmp.replace(path)


def open_drafts(household_id: str) -> int:
    root = drafts_dir()
    if not root.is_dir():
        return 0
    count = 0
    for entry in root.iterdir():
        try:
            count += load_draft(entry.name).get("householdId") == household_id
        except DraftError:
            continue
    return count


def list_drafts(household_id: str | None, skip: set[str]) -> list[dict[str, Any]]:
    """The open drafts of a family (None: those with no family), newest first, without the ones in `skip`."""
    cleanup_drafts()
    root = drafts_dir()
    if not root.is_dir():
        return []
    found = []
    for entry in root.iterdir():
        try:
            meta = load_draft(entry.name)
        except DraftError:
            continue
        if meta.get("householdId") == household_id and meta["id"] not in skip:
            found.append(meta)
    found.sort(key=lambda m: m["created"], reverse=True)
    return [
        {
            "draftId": m["id"],
            "createdAt": m["created"],
            "updatedAt": m["updated"],
            "tracks": len(m["tracks"]),
            "seconds": sum(t["duration"] for t in m["tracks"]),
            "title": (m.get("prefill") or {}).get("title") or (m["tracks"][0]["title"] if m["tracks"] else ""),
        }
        for m in found
    ]


def new_draft(household_id: str | None = None, created_by: str | None = None, limit: int | None = None) -> dict[str, Any]:
    """A draft belonging to a family and a person (no family: the server admin's). `limit` caps the family's open drafts."""
    cleanup_drafts()
    with _lock:
        if household_id and limit is not None and open_drafts(household_id) >= limit:
            raise DraftError(
                f"Your family has {limit} unfinished cards. Finish or discard one first (unused ones are cleared after a day).", 409
            )
        draft_id = secrets.token_hex(8)
        folder = draft_dir(draft_id)
        folder.mkdir(parents=True)
        meta = {"id": draft_id, "created": time.time(), "updated": time.time(), "tracks": [], "embeddedCover": False,
                "uploadedCover": False, "householdId": household_id, "createdBy": created_by, "prefill": None}
        _save_draft(meta)
    return meta


def delete_draft(draft_id: str) -> bool:
    folder = draft_dir(draft_id)
    with _lock:  # nothing may be written into the folder while it goes
        existed = folder.is_dir()
        shutil.rmtree(folder, ignore_errors=True)
        for key in [k for k in _pauses if k[0] == draft_id]:
            _pauses.pop(key, None)
    return existed


def set_prefill(draft_id: str, title: str, author: str, description: str, language: str) -> None:
    """What the card's details should start as, kept with the draft."""
    with _lock:
        meta = load_draft(draft_id)
        meta["prefill"] = {"title": title, "author": author, "description": description, "language": language}
        _save_draft(meta)


def cleanup_drafts(now: float | None = None) -> int:
    """Deletes drafts untouched for 24 hours (and folders with no draft file), except one a make job is using."""
    now = now or time.time()
    root = drafts_dir()
    if not root.is_dir():
        return 0
    removed = 0
    for entry in root.iterdir():
        try:
            if not entry.is_dir():
                continue
            busy = entry / ".busy"
            if busy.exists() and now - busy.stat().st_mtime < DRAFT_TTL_SECONDS:
                continue
            meta = entry / "draft.json"
            touched = meta.stat().st_mtime if meta.exists() else entry.stat().st_mtime
            if now - touched > DRAFT_TTL_SECONDS:
                shutil.rmtree(entry, ignore_errors=True)
                removed += 1
        except OSError:
            continue
    return removed


def _natural(name: str) -> list[Any]:
    return [int(p) if p.isdigit() else p.casefold() for p in re.split(r"(\d+)", name)]


def guess_title(filename: str) -> str:
    """A track title from a file name: no extension, no leading track number, underscores as spaces."""
    stem = re.sub(r"\.[A-Za-z0-9]{1,5}$", "", Path(filename or "").name.strip())
    trimmed = re.sub(r"^\s*(?:track[\s_]*)?\d{1,3}[\s_]*[-._)\]]+[\s_]*", "", stem, flags=re.I)
    clean = lambda text: " ".join(text.replace("_", " ").split())  # noqa: E731
    return (clean(trimmed) or clean(stem) or "Track")[:TRACK_TITLE_MAX]


def draft_view(meta: dict[str, Any]) -> dict[str, Any]:
    return {
        "draftId": meta["id"],
        "tracks": [
            {
                "id": t["id"],
                "name": t["name"],
                "duration": t["duration"],
                "title": t["title"],
                "hasChapters": len(t["chapters"]) >= 2,
                "chapters": t["chapters"],
                "splitMarks": bool(t.get("splitMarks")),
            }
            for t in meta["tracks"]
        ],
        "prefill": meta.get("prefill"),
        "podcast": bool(meta.get("podcast")),
        "cover": {
            "available": cover_source(meta) is not None, "source": cover_source(meta), "from": cover_from(meta),
            "upload": bool(meta.get("uploadedCover")), "embedded": bool(meta.get("embeddedCover")), "ai": bool(meta.get("aiCover")),
        },
    }


def cover_source(meta: dict[str, Any]) -> str | None:
    """'upload' when the admin sent a picture, else 'embedded' when an audio file has one, else None."""
    if meta.get("uploadedCover"):
        return "upload"
    if meta.get("embeddedCover"):
        return "embedded"
    return None


def cover_from(meta: dict[str, Any]) -> str | None:
    """The source ("youtube", "podcast", "librivox", "archive") an import took the 'upload' picture from. None for a picture
    a person sent or one found in the audio."""
    return meta.get("coverFrom") if cover_source(meta) == "upload" else None


def cover_file(meta: dict[str, Any], which: str | None = None) -> tuple[Path, str] | None:
    """The picture `which` ('upload', 'embedded' or 'ai'), or without it the one the draft shows."""
    folder = draft_dir(meta["id"])
    if which in (None, "upload") and meta.get("uploadedCover") and (folder / "cover_upload.jpg").is_file():
        return folder / "cover_upload.jpg", "image/jpeg"
    if which in (None, "embedded") and meta.get("embeddedCover") and (folder / "cover_embedded.png").is_file():
        return folder / "cover_embedded.png", "image/png"
    if which == "ai" and meta.get("aiCover") and (folder / "cover_ai.jpg").is_file():
        return folder / "cover_ai.jpg", "image/jpeg"
    return None


def draft_bytes(draft_id: str) -> int:
    # The pauses found in a track are the server's own notes, not something the family uploaded.
    return sum(p.stat().st_size for p in draft_dir(draft_id).iterdir() if p.is_file() and not p.name.startswith("pauses-"))


def _protected(name: str) -> DraftError:
    return DraftError(
        f"{sanitize_name(name, 'That file')} is copy-protected, so it can't be used. Use a copy without protection.", 415
    )


def _check_name(name: str) -> str:
    ext = Path(name).suffix.lower()
    if ext in PROTECTED_EXTENSIONS:
        raise _protected(name)
    if ext not in AUDIO_EXTENSIONS and ext != ".zip":
        raise DraftError(f"{sanitize_name(name, 'That file')} is not an audio file (use mp3, m4a, m4b, aac, ogg, opus, flac or wav, or a .zip of them)", 415)
    return ext


def _expand_zip(path: Path, into: Path, budget: int) -> list[tuple[str, Path]]:
    """The audio files of a zip, copied to `into` under made-up names. Names inside the zip are used only as titles."""
    found: list[tuple[str, Path]] = []
    try:
        zf = zipfile.ZipFile(path)
    except (zipfile.BadZipFile, OSError):
        raise DraftError("That .zip could not be opened", 400) from None
    with zf:
        for i in zf.infolist():
            member = Path(i.filename)
            if member.suffix.lower() in PROTECTED_EXTENSIONS and "__MACOSX" not in member.parts and not member.name.startswith("."):
                raise _protected(member.name)
        infos = [
            i
            for i in zf.infolist()
            if not i.is_dir()
            and Path(i.filename).suffix.lower() in AUDIO_EXTENSIONS
            and "__MACOSX" not in Path(i.filename).parts
            and not Path(i.filename).name.startswith(".")
        ]
        if not infos:
            raise DraftError("That .zip has no audio files", 415)
        if len(infos) > MAX_DRAFT_FILES:
            raise DraftError(f"Too many audio files (at most {MAX_DRAFT_FILES})", 413)
        if sum(i.file_size for i in infos) > budget or any(i.file_size > MAX_FILE_BYTES for i in infos):
            raise DraftError("That .zip is too large", 413)
        for n, info in enumerate(sorted(infos, key=lambda i: _natural(i.filename))):
            target = into / f"zip-{uuid.uuid4().hex[:8]}-{n}{Path(info.filename).suffix.lower()}"
            written = 0
            try:
                with zf.open(info) as src, target.open("wb") as out:
                    while chunk := src.read(1024 * 1024):
                        written += len(chunk)
                        if written > info.file_size + 1024 or written > MAX_FILE_BYTES:  # the header lied
                            raise DraftError("That .zip is not valid", 400)
                        out.write(chunk)
            except Exception as exc:  # damaged, password protected or an unknown compression
                for done in [target, *(p for _name, p in found)]:
                    done.unlink(missing_ok=True)
                if isinstance(exc, DraftError):
                    raise
                raise DraftError("That .zip could not be opened", 400) from None
            found.append((Path(info.filename).name, target))
    return found


def set_podcast(draft_id: str, feed_url: str, episodes: dict[str, str], seen: int | None = None) -> None:
    """Which podcast episode each track is (trackId -> episodeId), and the date of the feed's newest episode when they were
    picked. Private: the draft view only says that there is one."""
    with _lock:
        meta = load_draft(draft_id)
        before = meta.get("podcast") or {}
        meta["podcast"] = {"feedUrl": feed_url, "episodes": {**(before.get("episodes") or {}), **episodes}, "seen": before.get("seen") or seen}
        _save_draft(meta)


def order_tracks(draft_id: str, key: Callable[[str], int]) -> None:
    with _lock:
        meta = load_draft(draft_id)
        meta["tracks"].sort(key=lambda t: key(t["id"]))
        _save_draft(meta)


def remove_tracks(draft_id: str, track_ids: list[str]) -> None:
    with _lock:
        meta = load_draft(draft_id)
        for t in meta["tracks"]:
            if t["id"] in track_ids:
                (draft_dir(draft_id) / t["file"]).unlink(missing_ok=True)
        meta["tracks"] = [t for t in meta["tracks"] if t["id"] not in track_ids]
        _save_draft(meta)


def check_follow(meta: dict[str, Any], req: dict[str, Any]) -> None:
    """A card can follow its podcast only when every track is one whole episode. Raises DraftError (422)."""
    episodes = (meta.get("podcast") or {}).get("episodes") or {}
    ids = [o["trackId"] for o in _outputs(meta, req)]
    whole = all(o["start"] is None for o in _outputs(meta, req))
    if not whole or len(set(ids)) != len(ids) or any(i not in episodes for i in ids):
        raise DraftError("Only whole episodes can be refreshed later.", 422)


def ingest(
    meta: dict[str, Any], received: list[tuple[str, Path]], title: str | None = None, many: bool = False
) -> list[dict[str, Any]]:
    """Adds uploaded files (original name, temporary file in the draft folder) to the draft; returns the new track dicts.

    Atomic: if one file is refused, the new files are removed, nothing is added and DraftError is raised. The temporary
    files are always removed."""
    if not audio_prep.available():
        for _n, p in received:
            p.unlink(missing_ok=True)
        raise DraftError("Audio tools (ffmpeg) are not installed on the server", 503)
    folder = draft_dir(meta["id"])
    made: list[Path] = []
    new_tracks: list[dict[str, Any]] = []
    embedded: bytes | None = None
    try:
        candidates: list[tuple[str, Path]] = []
        for name, tmp in received:
            ext = _check_name(name)
            if ext == ".zip":
                candidates += _expand_zip(tmp, folder, MAX_DRAFT_BYTES - draft_bytes(meta["id"]))
                made += [p for _n, p in candidates]
            else:
                candidates.append((name, tmp))
        if len(meta["tracks"]) + len(candidates) > MAX_DRAFT_FILES:
            raise DraftError(f"Too many audio files (at most {MAX_DRAFT_FILES})", 413)
        candidates.sort(key=lambda c: _natural(c[0]))
        for name, tmp in candidates:
            try:
                info = audio_prep.probe(tmp)
            except audio_prep.ProtectedAudio:
                raise _protected(name) from None
            except audio_prep.AudioPrepError as exc:
                raise DraftError(f"{sanitize_name(name, 'A file')}: {exc}", 415) from None
            track_id = secrets.token_hex(4)
            final = folder / f"{track_id}{Path(name).suffix.lower()}"
            tmp.replace(final)
            made.append(final)
            if embedded is None and not meta.get("embeddedCover") and info["hasCover"]:
                raw = audio_prep.extract_cover(final)
                if raw:
                    try:
                        embedded = clean_upload(raw)
                    except UploadError:
                        embedded = None
            new_tracks.append(
                {
                    "id": track_id,
                    "name": Path(name).name[:200],
                    "file": final.name,
                    "duration": round(info["duration"], 3),
                    "title": title[:TRACK_TITLE_MAX] if title else (
                        guess_title(name) if not info["title"] or many or len(candidates) > 1 else info["title"][:TRACK_TITLE_MAX]
                    ),
                    "chapters": info["chapters"],
                }
            )
        if draft_bytes(meta["id"]) > MAX_DRAFT_BYTES:
            raise DraftError("Too much audio in one card (4 GB at most)", 413)
    except BaseException:
        for p in made:
            p.unlink(missing_ok=True)
        raise
    finally:
        for _n, p in received:
            p.unlink(missing_ok=True)
    with _lock:
        meta = load_draft(meta["id"])
        meta["tracks"] += new_tracks
        if embedded is not None and not meta.get("embeddedCover"):
            (folder / "cover_embedded.png").write_bytes(embedded)
            meta["embeddedCover"] = True
        _save_draft(meta)
    return new_tracks


def set_uploaded_cover(draft_id: str, raw: bytes, source: str | None = None) -> dict[str, Any]:
    """Keeps a picture sent by the admin as the draft's cover (card-shaped JPEG), or one an import took from `source`.
    Raises UploadError."""
    art = compose_upload_art(raw)
    with _lock:
        meta = load_draft(draft_id)
        (draft_dir(draft_id) / "cover_upload.jpg").write_bytes(art)
        meta["uploadedCover"] = True
        meta["coverFrom"] = source
        _save_draft(meta)
    return meta


def set_ai_cover(draft_id: str, jpeg: bytes) -> dict[str, Any]:
    """Keeps a picture the AI made (already card-shaped) beside the draft's other pictures."""
    with _lock:
        meta = load_draft(draft_id)
        (draft_dir(draft_id) / "cover_ai.jpg").write_bytes(jpeg)
        meta["aiCover"] = True
        _save_draft(meta)
    return meta


# ---------------------------------------------------------------------------
# Splitting a track: pauses and marks
# ---------------------------------------------------------------------------


def find_track(meta: dict[str, Any], track_id: str) -> dict[str, Any]:
    track = next((t for t in meta["tracks"] if t["id"] == track_id), None)
    if not track:
        raise DraftError("Track not found", 404)
    return track


def track_file(meta: dict[str, Any], track_id: str) -> Path:
    path = draft_dir(meta["id"]) / find_track(meta, track_id)["file"]
    if not path.is_file():
        raise DraftError("Track not found", 404)
    return path


# Searches that are running, waiting their turn or have failed, by (draft, track). A finished one is a file in the draft.
_pauses: dict[tuple[str, str], dict[str, str]] = {}
_pause_queue: queue.Queue[tuple[str, str, str, float]] = queue.Queue()
_pause_worker: threading.Thread | None = None


def _pauses_path(draft_id: str, track_id: str) -> Path:
    return draft_dir(draft_id) / f"pauses-{track_id}.json"


def _stored_pauses(draft_id: str, track_id: str) -> list[tuple[float, float]] | None:
    try:
        return [(a, b) for a, b in json.loads(_pauses_path(draft_id, track_id).read_text(encoding="utf-8"))]
    except (OSError, ValueError, TypeError):
        return None


def pauses_view(meta: dict[str, Any], track_id: str) -> dict[str, Any]:
    """{state: none | running | done | error, message, options: {low, medium, high}} for one track."""
    track = find_track(meta, track_id)
    with _lock:
        job = dict(_pauses.get((meta["id"], track_id)) or {})
        quiet = _stored_pauses(meta["id"], track_id)
    options: dict[str, list[dict[str, Any]]] = {level: [] for level in audio_prep.PAUSE_LEVELS}
    if quiet is None:
        return {"state": job.get("state", "none"), "message": job.get("message", ""), "options": options}
    for level, min_pause in audio_prep.PAUSE_LEVELS.items():
        options[level] = audio_prep.silences_to_marks(quiet, track["duration"], min_pause)
    return {"state": "done", "message": "", "options": options}


def start_pauses(meta: dict[str, Any], track_id: str) -> None:
    """Looks for the pauses of a track in the background, unless that is done or under way already."""
    global _pause_worker
    track = find_track(meta, track_id)
    if not audio_prep.available():
        raise DraftError("Audio tools (ffmpeg) are not installed on the server", 503)
    key = (meta["id"], track_id)
    with _lock:
        if _stored_pauses(*key) is not None or _pauses.get(key, {}).get("state") == "running":
            return
        _pauses[key] = {"state": "running", "message": ""}
        _pause_queue.put((meta["id"], track_id, track["file"], track["duration"]))
        if _pause_worker is None or not _pause_worker.is_alive():
            _pause_worker = threading.Thread(target=_pause_loop, name="card-pauses", daemon=True)
            _pause_worker.start()


def _pause_loop() -> None:
    while True:  # one search at a time for the whole server
        _find_pauses(*_pause_queue.get())


def _find_pauses(draft_id: str, track_id: str, file_name: str, duration: float) -> None:
    key = (draft_id, track_id)
    try:
        path = draft_dir(draft_id) / file_name

        def gone() -> bool:  # the draft was deleted, or the track moved to a draft of its own
            return not path.is_file() or not _meta_path(draft_id).is_file()

        if gone():
            raise audio_prep.Cancelled()
        quiet = audio_prep.silences(path, duration, gone)
        with _lock:
            if not gone():
                target = _pauses_path(draft_id, track_id)
                tmp = target.with_suffix(".tmp")
                tmp.write_text(json.dumps(quiet), encoding="utf-8")
                tmp.replace(target)
            _pauses.pop(key, None)
    except audio_prep.Cancelled:
        _pauses.pop(key, None)
    except Exception as exc:
        print(f"[warn] Looking for pauses in draft {draft_id} failed: {type(exc).__name__}: {exc}")
        message = str(exc) if isinstance(exc, audio_prep.AudioPrepError) else "Couldn't look for pauses"
        with _lock:
            if _meta_path(draft_id).is_file():
                _pauses[key] = {"state": "error", "message": message}
            else:
                _pauses.pop(key, None)


def being_made(draft_id: str) -> bool:
    """True while a make job is using the draft."""
    with get_db() as db:
        row = abs_import.running_job(db, "create")
    return bool(row) and json.loads(row["items_json"])[0]["itemId"] == draft_id


def _clock(seconds: float) -> str:
    whole = int(abs(seconds))
    hours, minutes, secs = whole // 3600, whole % 3600 // 60, whole % 60
    text = f"{hours}:{minutes:02d}:{secs:02d}" if hours else f"{minutes}:{secs:02d}"
    return f"-{text}" if seconds < 0 else text


def _pieces(marks: list[dict[str, Any]], duration: float) -> list[dict[str, Any]]:
    """The chapters that a person's marks [{title, start}] make of a file: each ends where the next starts."""
    if not MIN_MARKS <= len(marks) <= MAX_MARKS:
        raise DraftError(f"Use between {MIN_MARKS} and {MAX_MARKS} times")
    starts = sorted(((round(m["start"], 3), " ".join(m["title"].split())) for m in marks), key=lambda m: m[0])
    for start, title in starts:
        if start < 0 or start > duration - audio_prep.MIN_CHAPTER_SECONDS:
            name = f' ("{title[:TRACK_TITLE_MAX]}")' if title else ""
            raise DraftError(f"{_clock(start)}{name} is not inside the track, which is {_clock(duration)} long")
    if starts[0][0] > 1:
        starts.insert(0, (0.0, "Intro"))
    else:
        starts[0] = (0.0, starts[0][1])
    if len(starts) > MAX_MARKS:
        raise DraftError(f"Use between {MIN_MARKS} and {MAX_MARKS} times")
    for (before, _t), (start, title) in zip(starts, starts[1:]):
        if round(start - before, 3) < 1:
            name = f' ("{title[:TRACK_TITLE_MAX]}")' if title else ""
            raise DraftError(f"{_clock(start)}{name} is less than a second after the one before")
    ends = [s for s, _t in starts[1:]] + [round(duration, 3)]
    return [
        {"title": title[:TRACK_TITLE_MAX] or f"Part {n}", "start": start, "end": end}
        for n, ((start, title), end) in enumerate(zip(starts, ends), 1)
    ]


def set_marks(draft_id: str, track_id: str, marks: list[dict[str, Any]]) -> dict[str, Any]:
    """Sets a track's chapters to a person's marks; no marks puts the file's own chapters back."""
    with _lock:
        meta = load_draft(draft_id)
        track = find_track(meta, track_id)
        if being_made(draft_id):
            raise DraftError("This card is being made. Wait for it to finish or cancel it.", 409)
        if marks:
            chapters = _pieces(marks, track["duration"])
            track.setdefault("originalChapters", track["chapters"])
            track["chapters"] = chapters
            track["splitMarks"] = True
        else:
            track["chapters"] = track.pop("originalChapters", track["chapters"])
            track["splitMarks"] = False
        _save_draft(meta)
    return meta


# ---------------------------------------------------------------------------
# One draft per track
# ---------------------------------------------------------------------------


def _own_card(meta: dict[str, Any], track: dict[str, Any]) -> tuple[dict[str, str], bytes | None]:
    """The prefill and the cover (PNG) of a card made of this track alone, from the file itself."""
    path = draft_dir(meta["id"]) / track["file"]
    try:
        info = audio_prep.probe(path)
    except audio_prep.AudioPrepError as exc:
        raise DraftError(f"{sanitize_name(track['name'], 'A file')}: {exc}") from None
    cover = None
    if info["hasCover"]:
        raw = audio_prep.extract_cover(path)
        if raw:
            try:
                cover = clean_upload(raw)
            except UploadError:
                cover = None
    tags = info["tags"]
    prefill = {
        "title": (tags.get("title") or tags.get("album") or track["title"])[:TRACK_TITLE_MAX],
        "author": (tags.get("artist") or tags.get("album_artist") or "")[:200],
        "description": "",
        "language": "",
    }
    return prefill, cover


def separate(draft_id: str, auto_icons: bool = False) -> list[str]:
    """Turns a draft of several tracks into one draft per track, moving the files. All or nothing. With auto_icons each
    new draft's prefill says autoIcons, so its "pictures from track names" switch starts on."""
    meta = load_draft(draft_id)
    if not 2 <= len(meta["tracks"]) <= MAX_SEPARATE_TRACKS:
        raise DraftError(f"Separate cards can be made from 2 to {MAX_SEPARATE_TRACKS} tracks")
    cards = {t["id"]: _own_card(meta, t) for t in meta["tracks"]}  # reading the files is slow: not under the lock
    folder = draft_dir(draft_id)
    with _lock:
        if being_made(draft_id):
            raise DraftError("This card is being made. Wait for it to finish or cancel it.", 409)
        meta = load_draft(draft_id)
        files = {t["file"] for t in meta["tracks"]}
        # An upload that is still arriving or being checked would be lost with the old draft.
        arriving = any(
            p.name.startswith(("incoming-", "zip-")) or (p.suffix.lower() in AUDIO_EXTENSIONS and p.name not in files)
            for p in folder.iterdir()
        )
        if arriving or {t["id"] for t in meta["tracks"]} != set(cards):
            raise DraftError("Audio is still being added. Try again when it is done.", 409)
        made: list[Path] = []
        moved: list[tuple[Path, Path]] = []
        ids: list[str] = []
        now = time.time()
        try:
            for n, track in enumerate(meta["tracks"]):
                new_id = secrets.token_hex(8)
                target = draft_dir(new_id)
                target.mkdir()
                made.append(target)
                for name in (track["file"], _pauses_path(draft_id, track["id"]).name):
                    if name == track["file"] or (folder / name).is_file():
                        os.replace(folder / name, target / name)
                        moved.append((folder / name, target / name))
                prefill, cover = cards[track["id"]]
                podcast = meta.get("podcast") or {}
                episode = (podcast.get("episodes") or {}).get(track["id"])
                if cover is not None:
                    (target / "cover_embedded.png").write_bytes(cover)
                _save_draft(
                    {
                        "id": new_id,
                        "created": now - n / 1000,  # the list is newest first: this keeps the tracks' order
                        "tracks": [track],
                        "embeddedCover": cover is not None,
                        "uploadedCover": False,
                        "householdId": meta.get("householdId"),
                        "createdBy": meta.get("createdBy"),
                        "prefill": {**prefill, "autoIcons": True} if auto_icons else prefill,
                        **({"podcast": {**podcast, "episodes": {track["id"]: episode}}} if episode else {}),
                    }
                )
                ids.append(new_id)
            _meta_path(draft_id).unlink()  # from here the old draft is gone
        except BaseException as exc:
            for old, new in moved:
                os.replace(new, old)
            for target in made:
                shutil.rmtree(target, ignore_errors=True)
            if not isinstance(exc, OSError):
                raise
            print(f"[warn] Separating draft {draft_id} failed: {type(exc).__name__}: {exc}")
            raise DraftError("Couldn't make separate cards", 500) from None
        delete_draft(draft_id)
    return ids


# ---------------------------------------------------------------------------
# Covers
# ---------------------------------------------------------------------------


def _font(size: int):
    try:
        return ImageFont.load_default(size=size)
    except TypeError:  # an old Pillow without a scalable default font
        return ImageFont.load_default()


def _wrap(draw: ImageDraw.ImageDraw, text: str, font, width: int, lines: int) -> list[str]:
    words = text.split()
    out: list[str] = []
    line = ""
    for w in words:
        trial = f"{line} {w}".strip()
        if draw.textlength(trial, font=font) <= width or not line:
            line = trial
        else:
            out.append(line)
            line = w
    if line:
        out.append(line)
    if len(out) > lines:
        out = out[:lines]
        out[-1] = out[-1].rstrip(" .,;:") + "..."
    return out


def generated_cover(title: str, author: str) -> bytes | None:
    """A plain typographic card picture (title at the top, author under it, on a colour taken from the title). Same input,
    same picture. None if Pillow cannot draw it."""
    try:
        w, h = CARD_SIZE
        seed = sum(ord(c) * (i + 3) for i, c in enumerate(title or "x"))
        hue = seed % 360
        base = Image.new("HSV", (1, 2))
        base.putpixel((0, 0), (hue * 255 // 360, 150, 215))
        base.putpixel((0, 1), (((hue + 25) % 360) * 255 // 360, 190, 120))
        img = base.convert("RGB").resize((w, h), Image.Resampling.BICUBIC)
        draw = ImageDraw.Draw(img)
        margin = 56
        y = 110
        title_font = _font(64)
        for line in _wrap(draw, one_line(title) or "Untitled", title_font, w - 2 * margin, 6):
            draw.text((w / 2, y), line, font=title_font, fill=(255, 255, 255), anchor="mt")
            y += 78
        if one_line(author):
            y += 28
            author_font = _font(36)
            for line in _wrap(draw, one_line(author), author_font, w - 2 * margin, 3):
                draw.text((w / 2, y), line, font=author_font, fill=(255, 255, 255, 220), anchor="mt")
                y += 46
        out = io.BytesIO()
        img.save(out, "JPEG", quality=90)
        return out.getvalue()
    except Exception as exc:
        print(f"[warn] No generated cover: {type(exc).__name__}")
        return None


def _cover_bytes(meta: dict[str, Any], choice: str | None, title: str, author: str) -> bytes | None:
    """The card picture (JPEG) for `choice`: 'upload', 'embedded', 'ai', 'generated', 'none', or None for automatic (the
    first of those that exists). A chosen one that is missing falls back to the automatic order."""
    if choice == "none":
        return None
    order = [choice] if choice in COVER_SOURCES else []
    order += [s for s in ("upload", "embedded", "generated") if s not in order]
    folder = draft_dir(meta["id"])
    for source in order:
        try:
            if source == "upload" and meta.get("uploadedCover"):
                return (folder / "cover_upload.jpg").read_bytes()
            if source == "embedded" and meta.get("embeddedCover"):
                return compose_upload_art((folder / "cover_embedded.png").read_bytes())
            if source == "ai" and meta.get("aiCover"):
                return (folder / "cover_ai.jpg").read_bytes()
        except (OSError, UploadError):
            continue
        if source == "generated":
            art = generated_cover(title, author)
            if art:
                return art
    return None


# ---------------------------------------------------------------------------
# The job
# ---------------------------------------------------------------------------


def create_job(
    db: sqlite3.Connection, draft_id: str, request: dict[str, Any], created_by: str | None, planned: int,
    household_id: str | None = None,
) -> str:
    job_id = uuid.uuid4().hex[:12]
    now = time.time()
    item = {"itemId": draft_id, "request": request}
    db.execute(
        """INSERT INTO abs_import_jobs (id, kind, source_id, status, total, items_json, households_json, created_by, household_id, created_at, updated_at)
           VALUES (?, 'create', '', 'running', ?, ?, '[]', ?, ?, ?, ?)""",
        (job_id, planned + 1, json.dumps([item]), created_by, household_id, now, now),
    )
    return job_id


def start_job(job_id: str) -> None:
    async def runner() -> None:
        try:
            await asyncio.to_thread(_run, job_id)
        except Exception as exc:
            abs_import._end(job_id, "interrupted", f"{type(exc).__name__}: {exc}")
        finally:
            abs_import._cancelled.discard(job_id)
            abs_import._tasks.pop(job_id, None)

    task = asyncio.get_running_loop().create_task(runner())
    abs_import._tasks[job_id] = task
    task.add_done_callback(lambda _t: abs_import._tasks.pop(job_id, None))


def _progress(job_id: str, done: int, total: int | None = None) -> None:
    with get_db() as db:
        if total is None:
            db.execute("UPDATE abs_import_jobs SET done = ?, updated_at = ? WHERE id = ?", (done, time.time(), job_id))
        else:
            db.execute("UPDATE abs_import_jobs SET done = ?, total = ?, updated_at = ? WHERE id = ?", (done, total, time.time(), job_id))


class _Flag:
    def __init__(self, cancel) -> None:
        self._cancel = cancel

    def is_set(self) -> bool:
        return self._cancel()


class _PackJob:
    """What abs_export.pack_7z needs from a job: a cancel flag and a place to keep the process."""

    def __init__(self, cancel) -> None:
        self.cancel = _Flag(cancel)
        self.proc = None


def _new_card_id(taken: set[str]) -> str:
    lowered = {t.casefold() for t in taken}
    while True:
        candidate = CARD_ID_PREFIX + "".join(secrets.choice(CARD_ID_ALPHABET) for _ in range(5))
        if candidate.casefold() not in lowered:
            taken.add(candidate)
            return candidate


def _card_txt(req: dict[str, Any], card_id: str, now: float) -> str:
    created = req.get("createdAt") or iso_time(now)
    updated = req.get("updatedAt") or iso_time(now)
    return (
        f"Title:: {one_line(req['title'])}\nAuthor:: {one_line(req['author'])}\nCardID:: {card_id}\nCategory:: {one_line(req['category'])}\n"
        f"Description:: {one_line(req['description'])}\nLanguages:: {one_line(req['language'])}\nAgeRange:: {one_line(req['age'])}\nVersion:: 1\n"
        f"CreatedAt:: {created}\nUpdatedAt:: {updated}\n"
    )


def unnamed(title: str) -> bool:
    """Whether a track title says nothing: empty, only digits and punctuation, or "Part 3" and the like."""
    flat = "".join(c for c in unicodedata.normalize("NFKD", (title or "").casefold()) if not unicodedata.combining(c))
    return not any(c.isalpha() for c in flat) or bool(_NUMBERED.fullmatch(flat))


def _check_icon(number: int | None, picture: str | None) -> None:
    if picture is not None:
        if number is not None:
            raise DraftError("A track can't have both a number and a picture", 400)
        if not icon_path(picture):
            raise DraftError("That icon is no longer available", 400)


def _piece(pieces: list[dict[str, Any]], part: dict[str, Any]) -> dict[str, Any]:
    """What the request set for this part of a split file, {} when nothing (the last one given wins)."""
    limit = PIECE_TOLERANCE + 1e-9
    for p in reversed(pieces):
        if abs(p["start"] - part["start"]) <= limit and abs(p["end"] - part["end"]) <= limit:
            return p
    return {}


def arrange(outputs: list[dict[str, Any]], order: list[dict[str, Any]] | None) -> list[dict[str, Any]]:
    """The planned tracks in the order the request gave them: the ones `order` names come in its order (by trackId, and
    for a track of a split file also by start and end; entries that match nothing are skipped), and each one it does not
    name follows the track it came after. The page does the same (web and Android)."""
    if not order:
        return outputs
    limit = PIECE_TOLERANCE + 1e-9
    waiting: dict[str, list[int]] = {}
    for i, o in enumerate(outputs):
        waiting.setdefault(o["trackId"], []).append(i)
    places: list[int] = []
    for ref in order:
        here = waiting.get(ref["trackId"], [])
        for i in here:
            o = outputs[i]
            if not o["piece"] or (abs(ref["start"] - o["from"]) <= limit and abs(ref["end"] - o["to"]) <= limit):
                here.remove(i)
                places.append(i)
                break
    named = set(places)
    for i in range(len(outputs)):
        if i not in named:
            places.insert(places.index(i - 1) + 1 if i else 0, i)
    return [outputs[i] for i in places]


def _outputs(meta: dict[str, Any], req: dict[str, Any]) -> list[dict[str, Any]]:
    """The tracks of the card: [{trackId, title, guess, piece, file, start, end, from, to, icon, iconId}] in the order they
    play (see arrange), from the requested draft tracks. start and end are what to cut (None: the whole file); from and to are the same in seconds,
    always set. piece marks a track of a split file; guess is its title without the one the request gave that piece."""
    by_id = {t["id"]: t for t in meta["tracks"]}
    folder = draft_dir(meta["id"])
    outs: list[dict[str, Any]] = []
    for want in req["tracks"]:
        t = by_id.get(want["id"])
        if not t:
            raise DraftError("A track in the request is not in the draft", 400)
        title = one_line(want.get("title") or "") or t["title"]
        _check_icon(want.get("iconNum"), want.get("iconId"))
        split = want.get("split")
        if split is None:
            split = bool(req.get("splitChapters"))
        if split and t.get("splitMarks"):
            plan = t["chapters"]  # a person's marks are the tracks, however long
        else:
            plan = audio_prep.split_plan(title, t["duration"], t["chapters"], split)
        for part in plan:
            whole = len(plan) == 1
            # A split file's own icon is not used: each piece has its own.
            own = {} if whole else _piece(want.get("pieces") or [], part)
            chosen = want if whole else own
            _check_icon(chosen.get("iconNum"), chosen.get("iconId"))
            outs.append(
                {
                    "trackId": t["id"],
                    "from": 0.0 if whole else part["start"],
                    "to": t["duration"] if whole else part["end"],
                    "title": one_line(own.get("title") or "") or part["title"],
                    "guess": part["title"],
                    "piece": not whole,
                    "file": folder / t["file"],
                    "start": None if whole else part["start"],
                    "end": None if whole else part["end"],
                    "icon": chosen.get("iconNum"),
                    "iconId": chosen.get("iconId"),
                }
            )
    if not outs:
        raise DraftError("Pick at least one track", 400)
    if len(outs) > MAX_CARD_TRACKS:
        raise DraftError(f"That would make {len(outs)} tracks (at most {MAX_CARD_TRACKS}). Turn off splitting or pick fewer files.", 400)
    return arrange(outs, req.get("order"))


def planned_tracks(meta: dict[str, Any], req: dict[str, Any], family: str | None = None) -> list[dict[str, Any]]:
    """The tracks `make` would write, as [{trackId, title, start, end, guess, piece, iconNum, iconId}] (see _outputs).
    Raises the DraftError that `make` answers with."""
    outs = _outputs(meta, req)
    lengths = {t["id"]: t["duration"] for t in meta["tracks"]}
    if family and sum(lengths[t["id"]] for t in req["tracks"]) > MAX_FAMILY_SECONDS:
        raise DraftError("That is too much audio for one card (100 hours at most)")
    return [
        {
            "trackId": o["trackId"], "title": one_line(o["title"]), "start": o["from"], "end": o["to"],
            "guess": one_line(o["guess"]), "piece": o["piece"], "iconNum": o["icon"], "iconId": o["iconId"],
        }
        for o in outs
    ]


def write_card_files(root: Path, req: dict[str, Any], card_id: str, tracks: list[tuple[int, str, float]], now: float) -> None:
    """card.txt, tracks.txt, playlist.json and then manifest.json (checksums of everything in `root`)."""
    (root / "card.txt").write_text(_card_txt(req, card_id, now), encoding="utf-8")
    (root / "tracks.txt").write_text(tracks_txt(tracks), encoding="utf-8")
    row = {"card_id": card_id, "title": req["title"], "author": req["author"], "category": req["category"]}
    (root / "playlist.json").write_text(playlist_json(row), encoding="utf-8")
    files = {p.relative_to(root).as_posix(): _sha(p) for p in sorted(root.rglob("*")) if p.is_file()}
    (root / "manifest.json").write_text(manifest_json(card_id, files), encoding="utf-8")


def pack_archive(root: Path, dest: Path, cancel) -> None:
    """Packs `root` into a .7z at `dest`. Nothing is left there when this fails."""
    try:
        pack_7z(_PackJob(cancel), root, dest)  # type: ignore[arg-type]
        if cancel():
            raise audio_prep.Cancelled()
    except BaseException:
        dest.unlink(missing_ok=True)
        raise


def pack_card(root: Path, final_name: str, cancel, before_move: Callable[[], None] | None = None) -> tuple[dict[str, Any], Path]:
    """Packs `root` into the archives folder as `final_name` and indexes it. Nothing is left there when this fails.
    `before_move` runs on the packed card just before it appears in the library; it may raise to stop."""
    part = archives.ARCHIVES_DIR / f".create_{uuid.uuid4().hex}.part"
    try:
        pack_archive(root, part, cancel)
        if before_move:
            before_move()
        final = archives.ARCHIVES_DIR / final_name
        part.replace(final)
    except BaseException:
        part.unlink(missing_ok=True)
        raise
    try:
        card = archives.index_single_archive(final)
    except Exception:
        final.unlink(missing_ok=True)
        raise audio_prep.AudioPrepError("The card was made but could not be read back") from None
    if not card:
        final.unlink(missing_ok=True)
        raise audio_prep.AudioPrepError("The card was made but could not be read back")
    return card, final


def small_mp3(path: Path) -> bool:
    """The audio is already an MP3 small enough for a card, so it need not be encoded a second time."""
    info = audio_prep.probe(path)
    return info["codec"] == "mp3" and 0 < info["bitRate"] <= COPY_MAX_BIT_RATE


def _copyable(meta: dict[str, Any], req: dict[str, Any], o: dict[str, Any]) -> bool:
    """A whole podcast episode, or a whole track of a copied card, that is already a small MP3 is kept as it is: encoding
    hours of audio again takes minutes per episode."""
    if req.get("normalise") or o["start"] is not None:
        return False
    episode = o["trackId"] in ((meta.get("podcast") or {}).get("episodes") or {})
    return bool(episode or (meta.get("prefill") or {}).get("duplicate")) and small_mp3(o["file"])


def _build(
    job_id: str, meta: dict[str, Any], req: dict[str, Any], work: Path, cancel, household_id: str | None, created_by: str | None
) -> dict[str, Any]:
    from . import card_refresh, submissions

    outs = _outputs(meta, req)
    total = len(outs) + 1
    _progress(job_id, 0, total)
    audio_dir_name = "audio_files"
    title = one_line(req["title"])
    root = work / "pack" / (sanitize_name(title).lstrip("-. ") or "Untitled")
    audio = root / audio_dir_name
    images = root / "images"
    audio.mkdir(parents=True)
    images.mkdir()

    encoded: list[tuple[int, str, Path]] = []
    for n, o in enumerate(outs, start=1):
        if cancel():
            raise audio_prep.Cancelled()
        dest = audio / f"{track_number(n, len(outs))} - {sanitize_name(o['title'], f'Track {n}')}.mp3"
        if _copyable(meta, req, o):
            audio_prep.copy_mp3(o["file"], dest, cancel)
        else:
            audio_prep.to_mp3(o["file"], dest, bool(req.get("normalise")), o["start"], o["end"], cancel)
        encoded.append((n, one_line(o["title"]), dest))
        _progress(job_id, n)

    durations = {n: audio_prep.probe(p)["duration"] for n, _t, p in encoded}
    cover = _cover_bytes(meta, req.get("coverDraft"), title, req["author"])
    if cover:
        (images / "cover_image.jpg").write_bytes(cover)
    matched = req.get("matchedIcons") or []  # by place in the card, from the request (routes_cards_create.make)
    for n, o in enumerate(outs, start=1):
        number = o["icon"] or n
        picture = o["iconId"] or (None if o["icon"] else matched[n - 1] if n <= len(matched) else None)
        path = icon_path(picture) if picture else None
        if path:
            icon = path.read_bytes()
        else:
            icon = number_icon_bytes(number) if 1 <= number <= NUMBER_ICON_MAX else None
        if icon:
            (images / f"{n}.png").write_bytes(icon)
    if not any(images.iterdir()):
        images.rmdir()

    with get_db() as db:
        taken = _taken_card_ids(db)
    archives_dir = archives.ARCHIVES_DIR
    archives_dir.mkdir(parents=True, exist_ok=True)
    now = time.time()
    for _attempt in range(10):
        card_id = _new_card_id(taken)
        final_name = archive_file_name(req["category"] or "audiobooks", title, card_id)
        if not (archives_dir / final_name).exists():
            break
    else:
        raise audio_prep.AudioPrepError("Couldn't find a free card ID")

    listed = [(n, t, durations[n]) for n, t, _p in encoded]
    write_card_files(root, req, card_id, listed, now)
    follow = None
    if req.get("followPodcast"):
        check_follow(meta, req)
        podcast = meta["podcast"]
        follow = [{"id": podcast["episodes"][o["trackId"]], "sha256": _sha(p)["sha256"]} for o, (_n, _t, p) in zip(outs, encoded)]
    placed = submissions.add_finished_card(
        root, final_name, card_id, kind="create", title=title, author=one_line(req["author"]), tracks=listed,
        household_id=household_id, created_by=created_by, cancel=cancel,
    )
    if follow and placed["status"] == "created":
        with get_db() as db:
            card_refresh.record(db, card_id, placed["slug"], meta["podcast"]["feedUrl"], follow, bool(req.get("normalise")), bool(req.get("autoIcons")),
                                bool(req.get("autoUpdate")), podcast.get("seen"))
    shutil.rmtree(work / "pack", ignore_errors=True)
    return {**placed, "cardId": card_id, "title": title, "count": len(outs)}


def _taken_card_ids(db: sqlite3.Connection) -> set[str]:
    from . import abs_cards

    return abs_cards.taken_card_ids(db)


def _submission_error() -> type[Exception]:
    from .submissions import SubmissionError

    return SubmissionError


def _run(job_id: str) -> None:
    def cancel() -> bool:
        return job_id in abs_import._cancelled

    with get_db() as db:
        row = abs_import.get_job(db, job_id)
        item = json.loads(row["items_json"])[0]
        created_by = row["created_by"]
        household_id = row["household_id"]
    draft_id, req = item["itemId"], item["request"]
    result: dict[str, Any] = {"itemId": draft_id, "title": req.get("title") or "", "status": "error"}
    work: Path | None = None
    cancelled = False
    ok = False
    try:
        meta = load_draft(draft_id)
        folder = draft_dir(draft_id)
        (folder / ".busy").write_text(job_id)
        work = folder / f"work-{job_id}"
        work.mkdir()
        built = _build(job_id, meta, req, work, cancel, household_id, created_by)
        keys = ("slug", "cardId", "title") if built["status"] == "created" else ("submissionId", "cardId", "title")
        result.update(status=built["status"], **{k: built[k] for k in keys})
        ok = True
        if built["status"] == "created":
            log_activity("create_card", user_id=created_by, card_slug=built["slug"], card_title=built["title"], client_name="Web",
                         details={"job": job_id, "tracks": built["count"], "bytes": built["bytes"]})
    except audio_prep.Cancelled:
        cancelled = True
    except (audio_prep.AudioPrepError, DraftError, _submission_error()) as exc:
        result["message"] = str(exc)
    except Exception as exc:
        print(f"[warn] Creating card from draft {draft_id} failed: {type(exc).__name__}: {exc}")
        result["message"] = "Couldn't make this card"
    finally:
        if work:
            shutil.rmtree(work, ignore_errors=True)
        try:
            (draft_dir(draft_id) / ".busy").unlink(missing_ok=True)
        except DraftError:
            pass
    if ok:
        delete_draft(draft_id)
    if cancelled:
        return  # the cancel route already ended the job
    with get_db() as db:
        row = abs_import.get_job(db, job_id)
        db.execute(
            "UPDATE abs_import_jobs SET results_json = ?, done = ?, total = ?, updated_at = ? WHERE id = ?",
            (json.dumps([result]), row["total"], row["total"], time.time(), job_id),
        )
    abs_import._end(job_id, "done")
