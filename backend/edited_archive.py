"""A card's .7z with the edits made in Lantern: details, track titles, icons and cover.

The stored archive is only read. It is unpacked into a work folder under DATA_DIR/edited_archives, changed there and packed
again; nothing is written to the archives folder or the cache. A copy is a background job (one thread each, two working at a
time), seen only by the user who started it, and deleted an hour after it is ready.

The unpacked files are untrusted: links are removed before anything is read, and no path written inside the archive
(restoration-map.json) is ever opened.
"""
from __future__ import annotations

import json
import shutil
import subprocess
import threading
import time
from pathlib import Path
from typing import Any

from . import abs_export, archives, db as dbmod, icon_store
from .abs_export import (
    Cancelled, ExportError, _sha, archive_file_name, manifest_json, one_line, pack_7z, sanitize_name, track_number, tracks_txt,
)
from .card_overrides import FIELD_KEYS, apply_track_titles, art_path, load_overrides
from .db import get_db

KEEP_SECONDS = 3600
MAX_RUNNING = 2
MARGIN_BYTES = 50 * 1024 * 1024
# A file name may be 255 bytes; this leaves room for the number, the suffix and a " (2)".
MAX_TITLE_BYTES = 200
FAILED = "The copy could not be made"
CHANGED = "The card changed while the copy was being made. Try again."

JOBS: dict[str, "Job"] = {}
JOBS_LOCK = threading.Lock()
_slots = threading.Semaphore(MAX_RUNNING)


def folder() -> Path:
    return dbmod.DATA_DIR / "edited_archives"


class Job(abs_export.Job):
    def __init__(self, slug: str, user_id: str) -> None:
        super().__init__(slug, "edited")
        self.user_id = user_id
        self.timer: threading.Timer | None = None

    def dir(self) -> Path:
        return folder() / self.id


# ---------------------------------------------------------------------------
# Jobs
# ---------------------------------------------------------------------------


def cleanup_all() -> None:
    """Empties the folder, at startup: a restart forgets every job."""
    with JOBS_LOCK:
        for job in JOBS.values():
            job.cancel.set()
            if job.timer:
                job.timer.cancel()
        JOBS.clear()
    shutil.rmtree(folder(), ignore_errors=True)


def get_job(job_id: str, user_id: str) -> Job | None:
    with JOBS_LOCK:
        job = JOBS.get(job_id)
    return job if job and job.user_id == user_id else None


def snapshot(card: dict[str, Any]) -> dict[str, Any]:
    """The card and its edits as they are now, with the new pictures read, so a later edit cannot mix into the copy."""
    with get_db() as db:
        edits = load_overrides(db).get(card["slug"], {})
    cover_path = art_path(edits.get("art") or "")
    icons = {}
    for num, icon_id in edits.get("trackIcons", {}).items():
        path = icon_store.icon_path(icon_id)
        if path:
            icons[num] = path.read_bytes()
    return {"card": card, "edits": edits, "cover": cover_path.read_bytes() if cover_path else None, "icons": icons}


def start(card: dict[str, Any], user_id: str) -> Job:
    """Queue a copy of an archive card (as get_card_by_slug returns it). The user's earlier copy is cancelled and removed.
    Raises ExportError (not enough disk space) and FileNotFoundError (the archive is gone)."""
    size = (archives.ARCHIVES_DIR / card["archiveName"]).stat().st_size
    taken = snapshot(card)
    with JOBS_LOCK:
        earlier = [JOBS.pop(jid) for jid, j in list(JOBS.items()) if j.user_id == user_id]
    for old in earlier:
        cancel_job(old)
    folder().mkdir(parents=True, exist_ok=True)
    # The unpacked card and the packed copy are both on disk for a while.
    if shutil.disk_usage(folder()).free < 2 * size + MARGIN_BYTES:
        raise ExportError("Not enough free disk space to make this copy")
    job = Job(card["slug"], user_id)
    with JOBS_LOCK:
        JOBS[job.id] = job
    threading.Thread(target=_run, args=(job, taken), name=f"edited-archive-{job.id[:8]}", daemon=True).start()
    return job


def cancel_job(job: Job) -> None:
    """Stops a copy being made, or deletes a finished one."""
    with JOBS_LOCK:
        job.cancel.set()
        running = job.status == "running"
        if job.status != "error":
            job.status = "cancelled"
            job.step = "Canceled"
        job.finished_at = job.finished_at or time.time()
        if job.timer:
            job.timer.cancel()
        proc = job.proc
    if proc and proc.poll() is None:
        try:
            proc.kill()
        except OSError:
            pass
    if not running:  # a running job deletes its own folder once it has stopped
        _discard(job)


def _discard(job: Job) -> None:
    shutil.rmtree(job.dir(), ignore_errors=True)
    job.path = None
    job.size = None


def _expire(job: Job) -> None:
    with JOBS_LOCK:
        JOBS.pop(job.id, None)
    _discard(job)


def _check(job: Job) -> None:
    if job.cancel.is_set():
        raise Cancelled()


def _set(job: Job, progress: float, step: str) -> None:
    job.progress = progress
    job.step = step


def _run(job: Job, taken: dict[str, Any]) -> None:
    while not _slots.acquire(timeout=0.1):
        if job.cancel.is_set():
            return
    try:
        with JOBS_LOCK:
            if job.cancel.is_set():
                return
            job.status = "running"
        out = build(job, taken)
        with JOBS_LOCK:
            _check(job)
            job.path = out
            job.size = out.stat().st_size
            job.progress, job.step = 1.0, "Done"
            job.finished_at = time.time()
            job.timer = threading.Timer(KEEP_SECONDS, _expire, args=(job,))
            job.timer.daemon = True
            job.timer.start()
            job.status = "done"
    except Exception as exc:
        with JOBS_LOCK:
            # A killed tool fails like a broken one, so a cancel is told apart by its flag.
            if job.cancel.is_set() or isinstance(exc, Cancelled):
                job.status, job.step = "cancelled", "Canceled"
            else:
                if not isinstance(exc, ExportError):
                    print(f"[warn] Edited copy {job.id[:8]} of {job.slug} failed: {type(exc).__name__}: {exc}")
                job.error = str(exc) if isinstance(exc, ExportError) else FAILED
                job.status, job.step = "error", "Failed"
            job.finished_at = time.time()
        _discard(job)
    finally:
        job.proc = None
        _slots.release()


# ---------------------------------------------------------------------------
# Building the copy
# ---------------------------------------------------------------------------


def _unpack(job: Job, archive: Path, into: Path) -> None:
    """Everything in one pass and without member names: bsdtar reads `[` and `*` in a name as a pattern."""
    into.mkdir(parents=True)
    proc = subprocess.Popen(["bsdtar", "-xf", str(archive), "-C", str(into)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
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
    archives.remove_unsafe_entries(into)
    if proc.returncode != 0:
        raise ExportError("The card file could not be opened")


def _safe_name(text: str, fallback: str) -> str:
    name = sanitize_name(text, fallback)
    return name.encode("utf-8")[:MAX_TITLE_BYTES].decode("utf-8", "ignore").strip(" .") or fallback


def _layout(into: Path, work: Path, title: str) -> tuple[Path, Path, Path]:
    """(folder the member names start from, the top folder to pack, the card's folder). An archive without one top folder
    gets one."""
    entries = list(into.iterdir())
    if len(entries) == 1 and entries[0].is_dir() and entries[0].name not in ("audio_files", "images"):
        base, top = into, entries[0]
    else:
        # Never starts with "-": the folder name is also an argument of bsdtar and 7z.
        top = work / "pack" / (_safe_name(title, "Untitled").lstrip("-. ") or "Untitled")
        top.parent.mkdir()
        into.rename(top)
        base = top
    root = archives.find_card_root(base)
    return base, top, top if root == base else root


def _card_txt(path: Path, meta: dict[str, str], edited: dict[str, str]) -> None:
    """Changes only the lines of the edited fields, adding one that is missing. Without a card.txt, writes the card's details."""
    if not path.is_file():
        path.write_text("".join(f"{one_line(k)}:: {one_line(str(v))}\n" for k, v in meta.items()), encoding="utf-8")
        return
    if not edited:
        return
    # surrogateescape: bytes of other lines that are not UTF-8 are written back as they were.
    lines = path.read_bytes().decode("utf-8", "surrogateescape").splitlines(keepends=True)
    missing = dict(edited)
    out = []
    for line in lines:
        key = line.split("::", 1)[0].strip().lstrip("\ufeff") if "::" in line else ""
        if key in edited:
            ending = line[len(line.rstrip("\r\n")):]
            line = f"{key}:: {edited[key]}{ending}"
            missing.pop(key, None)
        out.append(line)
    if missing:
        if out and not out[-1].endswith(("\n", "\r")):
            out[-1] += "\n"
        out += [f"{key}:: {value}\n" for key, value in missing.items()]
    path.write_bytes("".join(out).encode("utf-8", "surrogateescape"))


def _rename_audio(base: Path, root: Path, stage: Path, tracks: list[dict[str, Any]]) -> dict[str, str]:
    """Names each track's own file "{number} - {title}" and returns {old path: new path}, both relative to the card's folder.
    A shared file is copied for the later track. Files of no track stay; a new name never overwrites one."""
    total = max([len(tracks), *(int(t["num"]) for t in tracks)])
    stage.mkdir()
    staged: dict[str, tuple[Path, Path]] = {}  # member -> (where it was, where it waits)
    moves: list[tuple[dict[str, Any], str]] = []
    # All files are moved aside first, so tracks can swap names.
    for t in tracks:
        member = t.get("audioMember")
        if not member:
            continue
        if member not in staged:
            source = base / member.lstrip("/")
            if not source.is_file() or not source.resolve().is_relative_to(base.resolve()):
                continue
            waiting = stage / str(len(staged))
            source.rename(waiting)
            staged[member] = (source, waiting)
        moves.append((t, member))

    renamed: dict[str, str] = {}
    placed: dict[str, Path] = {}
    for t, member in moves:
        old, waiting = staged[member]
        num = int(t["num"])
        stem = f"{track_number(num, total)} - {_safe_name(t.get('title') or '', f'Track {num}')}"
        dest = old.parent / f"{stem}{old.suffix}"
        again = 2
        while dest.exists():
            dest = old.parent / f"{stem} ({again}){old.suffix}"
            again += 1
        if member in placed:
            shutil.copyfile(placed[member], dest)
            continue
        waiting.rename(dest)
        placed[member] = dest
        if old.is_relative_to(root):
            renamed[old.relative_to(root).as_posix()] = dest.relative_to(root).as_posix()
    return renamed


def _read_json(path: Path) -> Any:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, RecursionError):
        return None


def _write_json(path: Path, data: Any) -> None:
    try:
        raw = (json.dumps(data, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    except (ValueError, RecursionError):  # text that cannot be written back: leave the file as it was
        return
    path.write_bytes(raw)


def _restoration_map(path: Path, renamed: dict[str, str]) -> None:
    """The paths in it are only compared and replaced, never opened."""
    data = _read_json(path)
    entries = data.get("audio") if isinstance(data, dict) else None
    if not isinstance(entries, list):
        return
    changed = False
    for entry in entries:
        if isinstance(entry, dict) and isinstance(entry.get("path"), str) and entry["path"] in renamed:
            entry["path"] = renamed[entry["path"]]
            changed = True
    if changed:
        _write_json(path, data)


def _playlist(path: Path, edited: dict[str, str]) -> None:
    data = _read_json(path)
    if not isinstance(data, dict) or not {"Title", "Author", "Category"} & edited.keys():
        return
    if "Title" in edited:
        data["title"] = edited["Title"]
    under = {name: edited[key] for name, key in (("author", "Author"), ("category", "Category")) if key in edited}
    if under and isinstance(data.setdefault("metadata", {}), dict):
        data["metadata"].update(under)
    _write_json(path, data)


def _remove_images(images: Path, pattern: str) -> None:
    while found := archives.find_image(images, pattern):
        found.unlink()


def _pictures(images: Path, cover: bytes | None, icons: dict[int, bytes], nums: set[int]) -> None:
    chosen = {num: png for num, png in icons.items() if num in nums}
    if cover or chosen:
        images.mkdir(exist_ok=True)
    for num, png in chosen.items():
        # Every name the card page would take for this track's icon.
        _remove_images(images, rf"(\d{{4}}-)?0*{num}|visual-{num - 1:04d}")
        (images / f"{num}.png").write_bytes(png)
    if cover:
        _remove_images(images, r"(\d+-)?cover(_image)?")
        (images / "cover_image.jpg").write_bytes(cover)


def _manifest(root: Path, card_id: str) -> None:
    path = root / "manifest.json"
    files = {
        p.relative_to(root).as_posix(): _sha(p) for p in sorted(root.rglob("*")) if p.is_file() and p != path
    }
    old = _read_json(path)
    if isinstance(old, dict):
        text = json.dumps({**old, "files": files}, indent=2, ensure_ascii=False) + "\n"
    else:
        text = manifest_json(card_id, files)
    path.write_text(text, encoding="utf-8")


def build(job: Job, taken: dict[str, Any]) -> Path:
    card = taken["card"]
    shown = apply_track_titles(card)
    meta = shown["card"]
    tracks = shown["tracks"]
    edited = {key: one_line(taken["edits"][field]) for field, key in FIELD_KEYS.items() if field in taken["edits"]}
    archive = archives.ARCHIVES_DIR / card["archiveName"]
    work = job.dir()
    work.mkdir(parents=True, exist_ok=True)

    _set(job, 0.05, "Opening the card")
    before = archive.stat()
    into = work / "unpacked"
    _unpack(job, archive, into)
    after = archive.stat()
    if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
        raise ExportError(CHANGED)

    _set(job, 0.5, "Adding your changes")
    base, top, root = _layout(into, work, meta.get("Title") or "")
    _card_txt(root / "card.txt", meta, edited)
    renamed = _rename_audio(base, root, work / "stage", tracks)
    listed = [(int(t["num"]), t.get("title") or f"Track {t['num']}", float(t.get("duration") or 0)) for t in tracks]
    (root / "tracks.txt").write_text(tracks_txt(listed), encoding="utf-8", errors="replace")
    _restoration_map(root / "restoration-map.json", renamed)
    _playlist(root / "playlist.json", edited)
    _pictures(root / "images", taken["cover"], taken["icons"], {int(t["num"]) for t in tracks})
    _check(job)
    _manifest(root, meta.get("CardID") or "")

    _check(job)
    _set(job, 0.75, "Packing your copy")
    card_id = (meta.get("CardID") or "").strip()
    job.file_name = (
        archive_file_name(meta.get("Category") or "", meta.get("Title") or "", card_id) if card_id else card["archiveName"]
    )
    # A short name on disk: the download name may be too long for a file.
    out = work / "copy.7z"
    pack_7z(job, top, out)
    shutil.rmtree(work / "unpacked", ignore_errors=True)
    shutil.rmtree(work / "pack", ignore_errors=True)
    shutil.rmtree(work / "stage", ignore_errors=True)
    return out
