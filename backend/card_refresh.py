"""Refreshing a card made from whole podcast episodes: the newest `keep` episodes, rebuilt in place.

The card keeps its card ID, file name (so its slug), cover, details, shares, shelves and tags. Episodes already on the card
are copied out of the old archive with their picture, byte for byte; new ones are downloaded and encoded (or kept, when already a small MP3) as the make job does. The old archive
is replaced only once the new one is packed and read back, with a hard link kept until it is indexed and the database is
updated; any failure leaves the old card.

What is kept by track number follows its episode (track titles, chosen icons, saved positions, ABS bookmarks); what was cached from the
old files is dropped (extracted and cast audio, loudness, icon library, cast, ABS and live sessions). card.txt gets
TracksChangedAt, so offline copies download again and old offline listening does not move the saved position.

A row in `podcast_cards` says a card follows a feed. Its `episodes_json` is {normalise, autoIcons, episodes: [{id, sha256}]}, the
episodes in track order; the checksum is how an episode is found in the old archive. `manualOrder` is set once the tracks were
rearranged (reorder below): a refresh then keeps the stored order and puts new episodes before it.

With `auto_update` on (off unless the admin asks for it), run_auto() looks at the card's feed every few hours and starts the same
job when an episode came out since the feed was last used for the card (`seen` in episodes_json, the date of the feed's newest episode
then). Only such episodes are added, in place of the oldest, so a card of hand-picked older episodes keeps them until something new
comes out. It waits while someone listens to the card or another source import runs.

reorder() rebuilds a card made in Lantern with its tracks in another order, by the same steps.
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import shutil
import sqlite3
import tempfile
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Callable

from . import abs_import, archives, audio_prep, cards_create, db as dbmod, icon_store, loudness, podcasts, sources
from .abs_export import _sha, iso_time, manifest_json, sanitize_name, track_number, tracks_txt
from .db import get_db, log_activity
from .sources import SourceError

logger = logging.getLogger(__name__)

CHANGED = "That card has changed since it was made, so it can't be refreshed."
DELETED = "That card was deleted or changed while it was refreshing."
REORDER_CHANGED = "This card has changed. Close it and open it again."
BUSY = "This card is being changed. Try again in a moment."

AUTO_TICK = 300  # seconds between looks for cards that are due
AUTO_EVERY = 3 * 3600  # how often one card's feed is read
AUTO_RETRY = 24 * 3600  # after a refresh that failed
LISTENING_SECONDS = 15 * 60  # a card played this recently is left alone: a refresh ends its sessions

# slug -> when a card whose feed or refresh failed may be tried again. Kept in memory only.
_auto_wait: dict[str, float] = {}

# Cards whose tracks are being rearranged right now.
_reordering: set[str] = set()
_reorder_lock = threading.Lock()


def refresh_running(db: sqlite3.Connection, slug: str) -> bool:
    job = abs_import.running_job(db, "source")
    if not job:
        return False
    items = json.loads(job["items_json"] or "[]")
    return any(i.get("source") == "podcast-refresh" and i.get("itemId") == slug for i in items)


def start_reorder(slug: str) -> bool:
    """Takes the card for a reorder, unless a refresh or another reorder has it."""
    with _reorder_lock:
        if slug in _reordering:
            return False
        _reordering.add(slug)
    with get_db() as db:
        busy = refresh_running(db, slug)
    if busy:
        end_reorder(slug)
    return not busy


def end_reorder(slug: str) -> None:
    with _reorder_lock:
        _reordering.discard(slug)


def init_podcast_cards(db: sqlite3.Connection) -> None:
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS podcast_cards (
            card_id TEXT PRIMARY KEY,
            slug TEXT NOT NULL,
            feed_url TEXT NOT NULL,
            episodes_json TEXT NOT NULL,
            keep INTEGER NOT NULL,
            updated_at REAL NOT NULL,
            checked_at REAL NOT NULL,
            auto_update INTEGER NOT NULL DEFAULT 0
        )
        """
    )
    if "auto_update" not in {r["name"] for r in db.execute("PRAGMA table_info(podcast_cards)")}:
        db.execute("ALTER TABLE podcast_cards ADD COLUMN auto_update INTEGER NOT NULL DEFAULT 0")


def record(
    db: sqlite3.Connection, card_id: str, slug: str, feed_url: str, episodes: list[dict[str, str]], normalise: bool,
    auto_icons: bool = False, auto_update: bool = False, seen: int | None = None,
) -> None:
    now = time.time()
    db.execute("DELETE FROM podcast_cards WHERE slug = ?", (slug,))
    db.execute(
        "INSERT OR REPLACE INTO podcast_cards (card_id, slug, feed_url, episodes_json, keep, updated_at, checked_at, auto_update) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        (card_id, slug, feed_url, json.dumps({"normalise": normalise, "autoIcons": auto_icons, "episodes": episodes, "seen": seen}), len(episodes), now, now,
         int(auto_update)),
    )
    _auto_wait.pop(slug, None)


def set_auto(db: sqlite3.Connection, slug: str, on: bool) -> bool:
    """Turns updating by itself on or off. False when the card does not follow a podcast."""
    _auto_wait.pop(slug, None)
    return db.execute("UPDATE podcast_cards SET auto_update = ? WHERE slug = ?", (int(on), slug)).rowcount > 0


def get_row(db: sqlite3.Connection, slug: str) -> sqlite3.Row | None:
    return db.execute("SELECT * FROM podcast_cards WHERE slug = ?", (slug,)).fetchone()


def forget(db: sqlite3.Connection, slug: str) -> None:
    db.execute("DELETE FROM podcast_cards WHERE slug = ?", (slug,))


def prune(db: sqlite3.Connection) -> None:
    """Drops the rows of cards whose archive is gone."""
    followed = [r["slug"] for r in db.execute("SELECT slug FROM podcast_cards")]
    if not followed:
        return
    # Listed after the rows are read, so a card made a moment ago is in it.
    there = {archives.slug_for_archive(p.name) for p in archives.ARCHIVES_DIR.glob("*.7z") if not p.name.startswith(".")}
    if not there:  # an empty folder is more likely a missing disk than every card deleted
        return
    for slug in followed:
        if slug not in there:
            forget(db, slug)


def status(db: sqlite3.Connection, slug: str) -> dict[str, Any]:
    row = get_row(db, slug)
    if not row:
        return {"follows": False, "keep": None, "episodeCount": None, "updatedAt": None, "checkedAt": None, "autoUpdate": False}
    return {
        "follows": True, "keep": row["keep"], "episodeCount": len(json.loads(row["episodes_json"])["episodes"]),
        "updatedAt": row["updated_at"], "checkedAt": row["checked_at"],
        "autoUpdate": bool(row["auto_update"]),
    }


def clean_leftovers() -> None:
    """Removes what a refresh that was stopped in the middle left behind."""
    for backup in archives.ARCHIVES_DIR.glob(".refresh_*.bak"):
        backup.unlink(missing_ok=True)
    for folder in dbmod.DATA_DIR.glob("podcast-refresh-*"):
        shutil.rmtree(folder, ignore_errors=True)


# ---------------------------------------------------------------------------
# The job
# ---------------------------------------------------------------------------


def _signature(path: Path) -> tuple[int, int]:
    """Says whether the file is still the same one. Without the inode: a network or merged disk may renumber it."""
    stat = path.stat()
    return (stat.st_size, stat.st_mtime_ns)


def _keep_copy(archive: Path, backup: Path) -> None:
    try:
        os.link(archive, backup)
    except OSError:  # a disk without hard links
        shutil.copy2(archive, backup)


def _unpack(archive: Path, into: Path) -> Path:
    members = [m for m in archives.list_7z_members(archive) if not m.endswith("/")]
    archives.safe_extract_members(archive, members, into)
    archives.remove_unsafe_entries(into)
    return archives.find_card_root(into)


def _card_text(old: str, now: float) -> str:
    """card.txt with the new dates; every other line stays as it was."""
    lines = [l for l in old.splitlines() if not l.startswith(("UpdatedAt::", "TracksChangedAt::"))]
    return "\n".join([*lines, f"UpdatedAt:: {iso_time(now)}", f"TracksChangedAt:: {now:.3f}"]) + "\n"


def _build(
    archive: Path, work: Path, stored: list[dict[str, str]], target: list[dict[str, Any]], downloads: dict[str, Path],
    normalise: bool, pictures: dict[str, str], cancel: Callable[[], bool],
) -> tuple[Path, list[dict[str, str]], list[float], list[float]]:
    """Writes the new card folder. Returns (folder, [{id, sha256}], old durations, new durations) in track order."""
    old_root = _unpack(archive, work / "old")
    old_tracks = archives.parse_tracks((old_root / "tracks.txt").read_text(encoding="utf-8"))
    by_sha = {_sha(p)["sha256"]: p for p in (old_root / "audio_files").iterdir() if p.is_file()}
    old_files = [by_sha.get(e["sha256"]) for e in stored]
    if len(old_tracks) != len(stored) or any(p is None for p in old_files):
        raise SourceError(CHANGED, 409)
    old_at = {e["id"]: i for i, e in enumerate(stored)}

    plan: list[tuple[int | None, Path, str, float, bytes | None]] = []
    (work / "new").mkdir(exist_ok=True)
    for n, episode in enumerate(target, 1):
        if cancel():
            raise audio_prep.Cancelled()
        was = old_at.get(episode["id"])
        picture = None
        if was is not None:
            plan.append((was, old_files[was], old_tracks[was]["title"], old_tracks[was]["duration"], None))
            continue
        dest = work / "new" / f"{n}.mp3"
        source = downloads[episode["id"]]
        if not normalise and cards_create.small_mp3(source):
            audio_prep.copy_mp3(source, dest, cancel)
        else:
            audio_prep.to_mp3(source, dest, normalise, None, None, cancel)
        matched = icon_store.icon_path(pictures[episode["id"]]) if episode["id"] in pictures else None
        if matched:
            picture = matched.read_bytes()
        plan.append((None, dest, cards_create.one_line(episode["title"]), audio_prep.probe(dest)["duration"], picture))
    root, listed, shas = _write(old_root, work, len(old_tracks), plan, cancel)
    episodes = [{"id": e["id"], "sha256": sha} for e, sha in zip(target, shas)]
    return root, episodes, [t["duration"] for t in old_tracks], [t[2] for t in listed]


def _write(
    old_root: Path, work: Path, old_count: int, plan: list[tuple[int | None, Path, str, float, bytes | None]],
    cancel: Callable[[], bool],
) -> tuple[Path, list[tuple[int, str, float]], list[str]]:
    """The new card folder from the old one. `plan` lists the tracks in their new order: (index on the old card or None,
    audio file, title, duration, picture for a new track). Returns (folder, tracks as listed, audio checksums)."""
    root = work / "pack" / old_root.name
    shutil.copytree(old_root, root, ignore=shutil.ignore_patterns("audio_files", "manifest.json"))
    audio = root / "audio_files"
    audio.mkdir()
    images = root / "images"
    images.mkdir(exist_ok=True)
    for n in range(1, old_count + 1):
        (images / f"{n}.png").unlink(missing_ok=True)

    shas: list[str] = []
    listed: list[tuple[int, str, float]] = []
    for n, (was, source, title, duration, picture) in enumerate(plan, 1):
        if cancel():
            raise audio_prep.Cancelled()
        dest = audio / f"{track_number(n, len(plan))} - {sanitize_name(title, f'Track {n}')}{source.suffix}"
        icon = icon_store.number_icon_bytes(n) if n <= icon_store.NUMBER_ICON_MAX else None
        shutil.copyfile(source, dest)
        if was is not None:
            chosen = old_root / "images" / f"{was + 1}.png"
            if chosen.is_file() and chosen.read_bytes() != icon_store.number_icon_bytes(was + 1):
                icon = chosen.read_bytes()  # an icon someone picked goes with its episode
        elif picture:
            icon = picture
        if icon:
            (images / f"{n}.png").write_bytes(icon)
        listed.append((n, title, duration))
        shas.append(_sha(dest)["sha256"])
    if not any(images.iterdir()):
        images.rmdir()

    now = time.time()
    card_txt = root / "card.txt"
    card_txt.write_text(_card_text(card_txt.read_text(encoding="utf-8"), now), encoding="utf-8")
    (root / "tracks.txt").write_text(tracks_txt(listed), encoding="utf-8")
    meta = archives.parse_kv_block(card_txt.read_text(encoding="utf-8"))
    files = {p.relative_to(root).as_posix(): _sha(p) for p in sorted(root.rglob("*")) if p.is_file()}
    (root / "manifest.json").write_text(manifest_json(meta.get("CardID", ""), files), encoding="utf-8")
    return root, listed, shas


def _match_new(archive: Path, new: list[dict[str, Any]]) -> dict[str, str]:
    """{episode id: icon id} for the new episodes a library picture fits, avoiding the pictures already on the card."""
    cards = archives.build_library()
    slug = archives.slug_for_archive(archive.name)
    with get_db() as db:
        icon_store.ensure_library(db, cards)
        on_card = {r["icon_id"] for r in db.execute("SELECT icon_id FROM icon_library WHERE card_slug = ?", (slug,))}
        found = icon_store.match(db, [e["title"] for e in new], used=on_card)
    return {e["id"]: icon for e, icon in zip(new, found) if icon}


def _read_back(packed: Path, work: Path) -> None:
    """Every file of the packed card matches its manifest, or AudioPrepError."""
    root = _unpack(packed, work / "check")
    files = json.loads((root / "manifest.json").read_text(encoding="utf-8"))["files"]
    if not files or any(not (root / name).is_file() or _sha(root / name)["sha256"] != f["sha256"] for name, f in files.items()):
        raise audio_prep.AudioPrepError("The card was made but could not be read back")


def _global(durations: list[float], seconds: float) -> tuple[int, float]:
    """(track index, seconds into it) for a position counted from the start of the card."""
    for i, duration in enumerate(durations):
        if seconds < duration or i == len(durations) - 1:
            return i, seconds
        seconds -= duration
    return 0, seconds


def _move_marks(
    db: sqlite3.Connection, slug: str, old_ids: list[str], new_ids: list[str], old_lengths: list[float], new_lengths: list[float]
) -> None:
    """Moves everything saved by track number to where its episode is now; what was on a dropped episode goes."""
    new_at = {e: i for i, e in enumerate(new_ids)}
    moved = {i + 1: new_at[e] + 1 for i, e in enumerate(old_ids) if e in new_at}
    added = any(e not in old_ids for e in new_ids)
    later = 0.001  # a place that moved counts as a little newer, so a phone that kept a copy takes the server's

    for row in db.execute("SELECT user_id, track_num, is_finished FROM playback_progress WHERE card_slug = ?", (slug,)).fetchall():
        num = moved.get(row["track_num"])
        key = (row["user_id"], slug)
        if num is None:
            db.execute("DELETE FROM playback_progress WHERE user_id = ? AND card_slug = ?", key)
        elif added and row["is_finished"]:
            # Not finished any more. The new episodes come first, so the card starts from the front.
            db.execute(
                "UPDATE playback_progress SET track_num = 1, position_sec = 0, total_sec = ?, is_finished = 0, updated_at = updated_at + ? "
                "WHERE user_id = ? AND card_slug = ?",
                (new_lengths[0], later, *key),
            )
        else:
            db.execute(
                "UPDATE playback_progress SET track_num = ?, updated_at = updated_at + ? WHERE user_id = ? AND card_slug = ?",
                (num, later if num != row["track_num"] else 0, *key),
            )

    marks = db.execute("SELECT * FROM abs_bookmarks WHERE card_slug = ?", (slug,)).fetchall()
    db.execute("DELETE FROM abs_bookmarks WHERE card_slug = ?", (slug,))
    for mark in marks:
        index, into = _global(old_lengths, mark["time"])
        num = moved.get(index + 1)
        if num is None:
            continue
        db.execute(
            "INSERT OR REPLACE INTO abs_bookmarks (user_id, card_slug, time, title, created_at) VALUES (?, ?, ?, ?, ?)",
            (mark["user_id"], slug, round(sum(new_lengths[: num - 1]) + into, 3), mark["title"], mark["created_at"]),
        )

    for column in ("track_titles", "track_icons"):
        row = db.execute(f"SELECT {column} FROM card_overrides WHERE slug = ?", (slug,)).fetchone()
        if row and row[column]:
            kept = {str(moved[int(n)]): v for n, v in json.loads(row[column]).items() if int(n) in moved}
            db.execute(f"UPDATE card_overrides SET {column} = ? WHERE slug = ?", (json.dumps(kept) if kept else None, slug))

    for table in ("cast_sessions", "abs_sessions", "active_streams"):
        db.execute(f"DELETE FROM {table} WHERE card_slug = ?", (slug,))
    loudness.forget(db, slug)
    db.execute("DELETE FROM icon_library WHERE card_slug = ?", (slug,))
    db.execute("DELETE FROM app_settings WHERE key = ?", (icon_store.SIGNATURE_KEY,))


def _swap(
    slug: str, archive: Path, signature: tuple[int, int], packed: Path, old_ids: list[str], new_ids: list[str],
    old_lengths: list[float], new_lengths: list[float], follow: Callable[[sqlite3.Connection], None],
) -> None:
    """Puts the packed card where the old one is and moves the saved marks, or leaves both as they were. `follow` updates
    the card's podcast row in the same transaction."""
    backup = archive.with_name(f".refresh_{uuid.uuid4().hex}.bak")
    # Nothing may be unpacking a track of the old card while the files change.
    locks = [archives.get_audio_lock(f"{slug}:{n}") for n in range(1, max(len(old_ids), len(new_ids)) + 1)]
    for lock in locks:
        lock.acquire()
    try:
        with archives.INDEX_LOCK:
            try:
                with get_db() as db:
                    db.execute("BEGIN IMMEDIATE")
                    if not archive.is_file() or _signature(archive) != signature:
                        raise SourceError(DELETED, 409)
                    _keep_copy(archive, backup)
                    _move_marks(db, slug, old_ids, new_ids, old_lengths, new_lengths)
                    follow(db)
                    os.replace(packed, archive)
                    if not archives.index_single_archive(archive):
                        raise audio_prep.AudioPrepError("The card was made but could not be read back")
            except BaseException:
                if backup.exists():
                    os.replace(backup, archive)
                    archives.index_single_archive(archive)
                raise
            finally:
                backup.unlink(missing_ok=True)
        shutil.rmtree(archives.AUDIO_TMP_DIR / slug, ignore_errors=True)
    finally:
        for lock in locks:
            lock.release()
    loudness.wake()


def _follow_refresh(db: sqlite3.Connection, slug: str, episodes: list[dict[str, str]], newest: int) -> None:
    row = get_row(db, slug)
    if not row:
        raise SourceError(DELETED, 409)
    keep = json.loads(row["episodes_json"])
    now = time.time()
    db.execute(
        "UPDATE podcast_cards SET episodes_json = ?, updated_at = ?, checked_at = ? WHERE slug = ?",
        (json.dumps({**keep, "episodes": episodes, "seen": max(keep.get("seen") or 0, newest) or None}), now, now, slug),
    )


def reorder(slug: str, card: dict[str, Any], order: list[int]) -> None:
    """Rebuilds the card with its tracks in `order` (every old track number once). Raises SourceError."""
    archive = archives.ARCHIVES_DIR / card["archiveName"]
    signature = _signature(archive)
    dbmod.DATA_DIR.mkdir(parents=True, exist_ok=True)
    # The refresh's names, so clean_leftovers removes what a stopped server leaves.
    work = Path(tempfile.mkdtemp(prefix="podcast-refresh-", dir=dbmod.DATA_DIR))
    packed = archive.with_name(f".create_{uuid.uuid4().hex}.part")
    try:
        old_root = _unpack(archive, work / "old")
        old_tracks = archives.parse_tracks((old_root / "tracks.txt").read_text(encoding="utf-8"))
        # Each track by its own file: two tracks may hold the same audio.
        members = [t.get("audioMember") for t in card["tracks"]]
        if (
            len(old_tracks) != len(members) or len(set(members)) != len(members)
            or not all(m and (work / "old" / m).is_file() for m in members)
        ):
            raise SourceError(REORDER_CHANGED, 409)
        plan = [
            (n - 1, work / "old" / members[n - 1], old_tracks[n - 1]["title"], old_tracks[n - 1]["duration"], None)
            for n in order
        ]
        root, listed, _shas = _write(old_root, work, len(old_tracks), plan, lambda: False)
        cards_create.pack_archive(root, packed, lambda: False)
        _read_back(packed, work)

        def follow(db: sqlite3.Connection) -> None:
            row = get_row(db, slug)
            if not row:
                return
            state = json.loads(row["episodes_json"])
            if len(state["episodes"]) == len(order):
                state["episodes"] = [state["episodes"][n - 1] for n in order]
                db.execute(
                    "UPDATE podcast_cards SET episodes_json = ?, updated_at = ? WHERE slug = ?",
                    (json.dumps({**state, "manualOrder": True}), time.time(), slug),
                )

        ids = [str(n) for n in range(1, len(order) + 1)]
        try:
            _swap(
                slug, archive, signature, packed, ids, [str(n) for n in order],
                [t["duration"] for t in old_tracks], [t[2] for t in listed], follow,
            )
        except SourceError:
            raise SourceError(REORDER_CHANGED, 409) from None
    finally:
        packed.unlink(missing_ok=True)
        shutil.rmtree(work, True)


def _add_newer(row: sqlite3.Row, state: dict[str, Any], episodes: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """The card's episodes with the ones published since the feed was last used put first, in place of the oldest."""
    stored = state["episodes"]
    have = {s["id"] for s in stored}
    at = {e["id"]: i for i, e in enumerate(episodes)}  # 0 is the newest
    if episodes[0]["date"]:
        seen = state.get("seen") or row["updated_at"]  # a card from before `seen` was kept
        newer = [e for e in episodes if (e["date"] or 0) > seen and e["id"] not in have]
    else:  # a feed without dates: what it lists before the card's episodes
        newer = episodes[: min((at[i] for i in have if i in at), default=0)]
    newer = newer[: row["keep"]]
    kept = sorted(stored, key=lambda s: at.get(s["id"], len(episodes)))[: row["keep"] - len(newer)]
    if state.get("manualOrder"):
        kept = [s for s in stored if s in kept]
    return [*newer, *kept]


async def _newest(row: sqlite3.Row, auto: bool = False) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Reads the feed: (the episodes the card should hold, in track order; those of them it does not hold yet). With `auto`
    only episodes that came out since the last time are added; otherwise the card becomes the newest ones."""
    state = json.loads(row["episodes_json"])
    stored = state["episodes"]
    have = {s["id"] for s in stored}
    feed = await podcasts.read_feed(row["feed_url"], fresh=True)
    if auto:
        target = _add_newer(row, state, feed["episodes"])
        return target, [e for e in target if e["id"] not in have]
    target = feed["episodes"][: row["keep"]]  # newest first
    if state.get("manualOrder"):
        # The order the admin set stays; episodes new to the card go before it, newest first.
        latest = {e["id"]: e for e in target}
        target = [e for e in target if e["id"] not in have] + [latest[s["id"]] for s in stored if s["id"] in latest]
    return target, [e for e in target if e["id"] not in have]


async def refresh(job_id: str, slug: str, created_by: str | None, cancelled: Callable[[], bool], auto: bool = False) -> dict[str, Any]:
    """The refresh job's work: its one result. Raises SourceError, audio_prep errors or sources._Cancelled."""
    if slug in _reordering:
        raise SourceError(BUSY, 409)
    card = await asyncio.to_thread(archives.get_card_by_slug, slug)
    with get_db() as db:
        row = get_row(db, slug)
    if not card or not row or not card.get("archiveName"):
        raise SourceError(DELETED, 404)
    archive = archives.ARCHIVES_DIR / card["archiveName"]
    signature = _signature(archive)
    title = card["card"].get("Title") or ""
    state = json.loads(row["episodes_json"])
    stored = state["episodes"]

    target, new = await _newest(row, auto)
    result: dict[str, Any] = {"itemId": slug, "title": title, "slug": slug}
    if not new:
        with get_db() as db:
            db.execute("UPDATE podcast_cards SET checked_at = ? WHERE slug = ?", (time.time(), slug))
        return {**result, "status": "same", "message": "No new episodes yet.", "added": 0}

    total = len(new) + 2  # building, then swapping
    sources._progress(job_id, 0, total)
    dbmod.DATA_DIR.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="podcast-refresh-", dir=dbmod.DATA_DIR))
    packed = archive.with_name(f".create_{uuid.uuid4().hex}.part")
    try:
        downloads: dict[str, Path] = {}
        budget = cards_create.MAX_DRAFT_BYTES
        async with sources._client() as client:
            for n, episode in enumerate(new, 1):
                path = work / f"new-{n:03d}{episode['ext']}"
                try:
                    budget -= await sources._download(
                        client, episode["url"], path, budget, cancelled, check=podcasts.check_url, types=podcasts.AUDIO_TYPES
                    )
                    await asyncio.to_thread(audio_prep.probe, path)
                except (SourceError, audio_prep.AudioPrepError) as exc:
                    raise SourceError(f"A new episode couldn't be used ({episode['title']}): {exc}") from None
                downloads[episode["id"]] = path
                sources._progress(job_id, n, total)
        pictures = await asyncio.to_thread(_match_new, archive, new) if state.get("autoIcons") else {}
        root, episodes, old_lengths, new_lengths = await asyncio.to_thread(
            _build, archive, work, stored, target, downloads, bool(state.get("normalise")), pictures, cancelled
        )
        await asyncio.to_thread(cards_create.pack_archive, root, packed, cancelled)
        await asyncio.to_thread(_read_back, packed, work)
        sources._progress(job_id, total - 1, total)
        if cancelled():
            raise sources._Cancelled
        await asyncio.to_thread(
            _swap, slug, archive, signature, packed, [e["id"] for e in stored], [e["id"] for e in episodes],
            old_lengths, new_lengths, lambda db: _follow_refresh(db, slug, episodes, max(e.get("date") or 0 for e in target)),
        )
    finally:
        packed.unlink(missing_ok=True)
        await asyncio.to_thread(shutil.rmtree, work, True)
    log_activity("podcast_refresh", user_id=created_by, card_slug=slug, card_title=title, client_name="Web",
                 details={"job": job_id, "added": len(new)})
    return {**result, "status": "refreshed", "added": len(new)}


# ---------------------------------------------------------------------------
# Updating by itself
# ---------------------------------------------------------------------------


def _ready(db: sqlite3.Connection, slug: str) -> sqlite3.Row | None:
    """The card's row when it may be updated now, else None."""
    row = get_row(db, slug)
    if not row or not row["auto_update"] or slug in _reordering or abs_import.running_job(db, "source"):
        return None
    listening = db.execute(
        "SELECT 1 FROM active_streams WHERE card_slug = ? AND last_heartbeat_at > ? LIMIT 1", (slug, time.time() - LISTENING_SECONDS)
    ).fetchone()
    return None if listening else row


async def _auto_one(slug: str) -> None:
    """Reads one card's feed and, when it has a new episode, runs the refresh job to its end."""
    with get_db() as db:
        row = _ready(db, slug)
    if not row:
        return
    try:
        _target, new = await _newest(row, auto=True)
    except SourceError:
        _auto_wait[slug] = time.time() + AUTO_EVERY
        return
    with get_db() as db:
        if not new:
            db.execute("UPDATE podcast_cards SET checked_at = ? WHERE slug = ?", (time.time(), slug))
            return
        if not _ready(db, slug):  # changed while the feed was read; the next look tries again
            return
        job_id = sources.create_job(db, "podcast-refresh", slug, None, {"auto": True})
    sources.start_job(job_id)
    task = abs_import._tasks.get(job_id)
    if task:
        await asyncio.wait([task])
    with get_db() as db:
        after = get_row(db, slug)
    if after and after["checked_at"] == row["checked_at"]:  # it failed or was cancelled
        _auto_wait[slug] = time.time() + AUTO_RETRY


async def auto_update_due() -> None:
    """Looks at every card that is due, one at a time."""
    now = time.time()
    with get_db() as db:
        due = [r["slug"] for r in db.execute(
            "SELECT slug FROM podcast_cards WHERE auto_update = 1 AND checked_at <= ? ORDER BY checked_at", (now - AUTO_EVERY,)
        )]
        if due:
            prune(db)
    for slug in due:
        if _auto_wait.get(slug, 0) > now:
            continue
        try:
            await _auto_one(slug)
        except Exception as exc:  # the message may hold the feed address, so only its kind is told
            logger.warning("Could not update a podcast card: %s", type(exc).__name__)
            _auto_wait[slug] = time.time() + AUTO_RETRY


async def run_auto() -> None:
    while True:
        await asyncio.sleep(AUTO_TICK)
        try:
            await auto_update_due()
        except Exception as exc:
            logger.warning("Could not look for podcast cards to update: %s", type(exc).__name__)
