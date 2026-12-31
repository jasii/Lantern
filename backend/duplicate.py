"""Copying a card into a new draft, so it can be changed and made into a card of its own. The original is not touched.

The job is a row of abs_import_jobs with kind 'duplicate' (see abs_import.py), so progress, cancel and the jobs list are the
ones of the import. The draft is made when the job is, and removed again when the job fails, is cancelled or is cut off by a
restart. Audio is unpacked from the card's archive, or fetched from the Audiobookshelf server with its key, which stays on
this server.
"""
from __future__ import annotations

import asyncio
import json
import shutil
import sqlite3
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Any, Callable

from . import abs_cards, abs_import, abs_sources, archives, audio_prep, card_refresh, cards_create, icon_store
from . import abs_source_client as remote
from .abs_export import ExportError, file_ext, one_line, sanitize_name
from .artwork import UploadError
from .card_overrides import apply_track_titles, art_path
from .chapters import chapter_marks, chapterize
from .db import get_db

PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
TOO_MUCH = "Too much audio in one card (4 GB at most)"


def create_job(card: dict[str, Any], created_by: str, household_id: str | None, limit: int) -> str:
    """Makes the empty draft and the job row. Raises DraftError (409) when a copy is running or the family has no room."""
    job_id = uuid.uuid4().hex[:12]
    now = time.time()
    title = (card.get("card") or {}).get("Title") or ""
    with cards_create._lock:
        with get_db() as db:
            if abs_import.running_job(db, "duplicate"):
                raise cards_create.DraftError("Another card is being copied. Wait for it to finish or cancel it.", 409)
        meta = cards_create.new_draft(household_id, created_by, limit)
        (cards_create.draft_dir(meta["id"]) / ".busy").write_text(job_id)
        item = {"itemId": card["slug"], "draftId": meta["id"], "title": title}
        try:
            with get_db() as db:
                db.execute(
                    """INSERT INTO abs_import_jobs (id, kind, source_id, status, total, items_json, households_json, created_by, household_id, created_at, updated_at)
                       VALUES (?, 'duplicate', '', 'running', ?, ?, '[]', ?, ?, ?, ?)""",
                    (job_id, len(card.get("tracks") or []) + 1, json.dumps([item]), created_by, household_id, now, now),
                )
        except sqlite3.Error:
            cards_create.delete_draft(meta["id"])
            raise
    return job_id


def cleanup_unfinished() -> None:
    """Called at startup: removes the drafts a copy was still filling when the server stopped."""
    with get_db() as db:
        rows = db.execute("SELECT items_json FROM abs_import_jobs WHERE kind = 'duplicate' AND status != 'done'").fetchall()
    for row in rows:
        cards_create.delete_draft(json.loads(row["items_json"])[0]["draftId"])


def start_job(job_id: str) -> None:
    async def runner() -> None:
        try:
            await asyncio.to_thread(_run, job_id)
        except Exception as exc:
            abs_import._end(job_id, "interrupted", type(exc).__name__)
        finally:
            abs_import._cancelled.discard(job_id)
            abs_import._tasks.pop(job_id, None)

    task = asyncio.get_running_loop().create_task(runner())
    abs_import._tasks[job_id] = task
    task.add_done_callback(lambda _t: abs_import._tasks.pop(job_id, None))


def _run(job_id: str) -> None:
    def cancel() -> bool:
        return job_id in abs_import._cancelled

    with get_db() as db:
        item = json.loads(abs_import.get_job(db, job_id)["items_json"])[0]
    draft_id = item["draftId"]
    result: dict[str, Any] = {"itemId": item["itemId"], "title": item["title"], "status": "error"}
    work: Path | None = None
    ok = False
    try:
        work = cards_create.draft_dir(draft_id) / f"work-{job_id}"
        work.mkdir()
        prefill = _fill(job_id, item["itemId"], draft_id, work, cancel)
        result.update(status="created", title=prefill["title"], draftId=draft_id, prefill=prefill)
        ok = True
    except audio_prep.Cancelled:
        pass
    except (audio_prep.AudioPrepError, cards_create.DraftError, ExportError) as exc:
        result["message"] = str(exc)
    except Exception as exc:  # the text of a request error can name the audio server
        print(f"[warn] Copying card {item['itemId']} failed: {type(exc).__name__}")
        result["message"] = "Couldn't copy this card"
    finally:
        if work:
            shutil.rmtree(work, ignore_errors=True)
        if not ok or cancel():
            cards_create.delete_draft(draft_id)
        else:
            (cards_create.draft_dir(draft_id) / ".busy").unlink(missing_ok=True)
    if cancel():
        return  # the cancel route already ended the job
    with get_db() as db:
        total = abs_import.get_job(db, job_id)["total"]
        db.execute(
            "UPDATE abs_import_jobs SET results_json = ?, done = ?, total = ?, updated_at = ? WHERE id = ?",
            (json.dumps([result]), total, total, time.time(), job_id),
        )
    abs_import._end(job_id, "done")


def _fill(job_id: str, slug: str, draft_id: str, work: Path, cancel: Callable[[], bool]) -> dict[str, Any]:
    """Puts the card's audio, picture and details into the draft and returns the draft's prefill."""
    card = archives.get_card_by_slug(slug)
    if not card:
        raise cards_create.DraftError("This card is no longer in the library", 404)
    shown = apply_track_titles(chapterize(card))
    meta = card.get("card") or {}
    files = card["tracks"]
    marks = chapter_marks(card)  # in the order the card plays them
    if len(files) > cards_create.MAX_DRAFT_FILES:
        raise cards_create.DraftError(f"Too many audio files (at most {cards_create.MAX_DRAFT_FILES})")

    if card.get("source") == abs_cards.SOURCE_NAME:
        fetch = _abs_audio(slug, work, cancel)
    else:
        fetch = _archive_audio(card, work)
    ids: list[str] = []
    for i in range(len(files)):
        if cancel():
            raise audio_prep.Cancelled()
        title = meta.get("Title") if marks else shown["tracks"][i]["title"]
        title = one_line(title or "") or f"Track {i + 1}"
        path = fetch(i)
        ext = path.suffix
        tmp = cards_create.draft_dir(draft_id) / f"incoming-{uuid.uuid4().hex}.part"
        path.replace(tmp)
        added = cards_create.ingest(cards_create.load_draft(draft_id), [(f"{sanitize_name(title)}{ext}", tmp)], title=title)
        ids.append(added[0]["id"])
        cards_create._progress(job_id, i + 1)

    def text(field: str, limit: int = 200) -> str:
        return one_line(str(meta.get(field) or ""))[:limit]

    prefill: dict[str, Any] = {
        "title": f"{text('Title', 193).removesuffix(' (copy)') or 'Untitled'} (copy)", "author": text("Author"),
        "description": text("Description", 5000), "language": text("Languages"), "category": text("Category"),
        "age": text("AgeRange"), "duplicate": True, "splitTracks": [], "trackIcons": [], "pieceIcons": [], "order": None,
    }
    icons = _icons(card, shown["tracks"])
    if marks:
        _carry_chapters(prefill, draft_id, ids[0], marks, [t["title"] for t in shown["tracks"]], icons)
    else:
        prefill["trackIcons"] = [{"trackId": track_id, **icon} for track_id, icon in zip(ids, icons) if icon]

    cover = _picture(shown.get("coverUrl"))
    if cover:
        try:
            cards_create.set_uploaded_cover(draft_id, cover, "card")
        except UploadError:
            print(f"[warn] The picture of card {slug} could not be copied")
    with cards_create._lock:
        draft = cards_create.load_draft(draft_id)
        draft["prefill"] = prefill
        cards_create._save_draft(draft)
    return prefill


def _carry_chapters(
    prefill: dict[str, Any], draft_id: str, track_id: str, marks: list[dict[str, Any]], titles: list[str],
    icons: list[dict[str, str] | None],
) -> None:
    """A one-file book: the chapters become the track's split marks; their icons and order go in the prefill."""
    duration = cards_create.load_draft(draft_id)["tracks"][0]["duration"]
    kept: list[tuple[float, int]] = []  # (start, place in the card), by time
    for start, place in sorted((m["start"], n) for n, m in enumerate(marks)):
        if start > duration - audio_prep.MIN_CHAPTER_SECONDS or (kept and start - kept[-1][0] < 1):
            continue
        kept.append((start, place))
    if len(kept) < cards_create.MIN_MARKS:
        if icons[0]:
            prefill["trackIcons"] = [{"trackId": track_id, **icons[0]}]
        return
    if kept[0][0] <= 1:
        kept[0] = (0.0, kept[0][1])
    meta = cards_create.set_marks(draft_id, track_id, [{"start": s, "title": titles[n]} for s, n in kept])
    # set_marks adds an "Intro" piece when the first chapter starts late: it has no place of its own.
    pieces = meta["tracks"][0]["chapters"][-len(kept):]
    at = {n: {"trackId": track_id, "start": p["start"], "end": p["end"]} for (_start, n), p in zip(kept, pieces)}
    prefill["splitTracks"] = [track_id]
    prefill["pieceIcons"] = [{**at[n], **icons[n]} for _start, n in kept if icons[n]]
    if list(at) != sorted(at):  # `at` is in time order
        prefill["order"] = [at[n] for n in sorted(at)]


def _icons(card: dict[str, Any], tracks: list[dict[str, Any]]) -> list[dict[str, str] | None]:
    """For each displayed track its chosen or own picture, kept in the icon store; None for the number icon."""
    chosen: dict[int, str] | None = None
    if card.get("source") == abs_cards.SOURCE_NAME:
        with get_db() as db:
            chosen = abs_cards.track_icon_ids(abs_cards.get_row(db, card["slug"]))
    out: list[dict[str, str] | None] = []
    for n, track in enumerate(tracks, 1):
        if chosen is None:
            data = _picture(track.get("iconUrl"))
        else:
            path = icon_store.icon_path(chosen.get(n) or "")
            data = path.read_bytes() if path else None
        plain = {icon_store.number_icon_bytes(num) for num in (n, track.get("fileTrack") or n)}
        icon = None
        if data and data not in plain:
            try:
                icon_id = icon_store.store_png(data) if data.startswith(PNG_MAGIC) else icon_store.save_uploaded_icon(data)
                icon = {"iconId": icon_id, "iconUrl": icon_store.icon_url(icon_id)}
            except UploadError:
                pass
        out.append(icon)
    return out


def _picture(url: str | None) -> bytes | None:
    """The bytes of a picture a card shows, from its address on this server."""
    if not url:
        return None
    path: Path | None = None
    if url.startswith("/cache/"):
        root = archives.CACHE_DIR.resolve()
        found = (root / urllib.parse.unquote(url[len("/cache/"):])).resolve()
        path = found if found.is_relative_to(root) else None
    elif url.startswith("/api/card-art/"):
        path = art_path(url.rsplit("/", 1)[1])
    elif url.startswith("/api/icons/"):
        path = icon_store.icon_path(url.rsplit("/", 1)[1].removesuffix(".png"))
    try:
        return path.read_bytes() if path else None
    except OSError:
        return None


def _archive_audio(card: dict[str, Any], work: Path) -> Callable[[int], Path]:
    """Unpacks the archive; the returned call gives a copy of the file of one track."""
    into = work / "card"
    card_refresh._unpack(archives.ARCHIVES_DIR / card["archiveName"], into)
    root = into.resolve()

    def fetch(i: int) -> Path:
        member = card["tracks"][i].get("audioMember")
        path = (root / member).resolve() if member else None
        if not path or not path.is_relative_to(root) or not path.is_file():
            raise cards_create.DraftError("An audio file of this card is missing")
        ext = path.suffix.lower()
        copy = work / f"track-{i}{ext if ext in cards_create.AUDIO_EXTENSIONS else '.m4a'}"
        shutil.copyfile(path, copy)  # two tracks may be the same file, so it is not moved
        return copy

    return fetch


def _abs_audio(slug: str, work: Path, cancel: Callable[[], bool]) -> Callable[[int], Path]:
    """The returned call downloads the file of one track from the Audiobookshelf server."""
    with get_db() as db:
        row = abs_cards.get_row(db, slug)
        source = abs_sources.get(db, row["source_id"])
    if not source:
        raise cards_create.DraftError("The audio server of this card is not set up any more")
    stored = json.loads(row["tracks"] or "[]")
    if sum(int(t.get("size") or 0) for t in stored) > cards_create.MAX_DRAFT_BYTES:
        raise cards_create.DraftError(TOO_MUCH)
    got = 0

    def fetch(i: int) -> Path:
        nonlocal got
        dest = work / f"track-{i}"
        try:
            client, res = remote.open_file(source["base_url"], source["api_key"], row["item_id"], stored[i]["ino"], None)
        except remote.AbsError:
            raise ExportError("The audio server could not be reached") from None
        try:
            if res.status_code != 200:
                raise ExportError("The audio server did not give a file")
            with dest.open("wb") as out:
                for chunk in res.iter_raw(65536):
                    if cancel():
                        raise audio_prep.Cancelled()
                    got += len(chunk)
                    if got > cards_create.MAX_DRAFT_BYTES:
                        raise cards_create.DraftError(TOO_MUCH)
                    out.write(chunk)
        except (ExportError, cards_create.DraftError, audio_prep.Cancelled):
            raise
        except Exception:
            raise ExportError("The audio download was interrupted") from None
        finally:
            res.close()
            client.close()
        return dest.rename(dest.with_suffix(file_ext(stored[i], dest)))

    return fetch
