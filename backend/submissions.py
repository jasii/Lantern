"""Cards a family adds: how they reach the library, and the ones waiting for the server admin.

Each household has `add_cards`: 'off', 'ask' (the default) or 'auto'. It is read again when a card is finished. A card made
by the server admin goes straight in. In 'ask' a finished card is packed into DATA_DIR/card_submissions/<id>.7z, outside
archives/, so no library scan sees it, and only moves into the library when the admin approves it. A card whose book is in
the library already is not stored again: the family gets the existing book ('auto') or asks for it (kind 'share').

A submission is 'waiting', 'approved' or 'declined'; 'deciding' is the short claim an approve, decline or withdraw holds so
that only one of them acts.
"""
from __future__ import annotations

import json
import re
import shutil
import sqlite3
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Callable

from . import archives, audio_prep, cards_create, sharing
from . import db as dbmod
from .auth import ADULT_ROLES
from .db import get_db, log_activity
from .faststart import make_faststart
from .households import role_in

MODES = ("off", "ask", "auto")
MAX_WAITING = 10
MAX_OPEN_DRAFTS = 3
LISTED = 50
LISTEN_TTL_SECONDS = 3600
ORPHAN_AGE_SECONDS = 3600
PENDING = ("waiting", "deciding")
SUBMISSION_ID = re.compile(r"[0-9a-f]{16}")

OFF_MESSAGE = "Adding cards has been turned off for your family"
FULL_MESSAGE = f"Your family has {MAX_WAITING} cards waiting for approval. Wait for a decision or withdraw one."
LOST_MESSAGE = "The waiting copy was lost. Please add it again."

_listen_lock = threading.Lock()


class SubmissionError(Exception):
    """A problem worded for the person, with the HTTP status a route answers with."""

    def __init__(self, message: str, status: int = 409) -> None:
        super().__init__(message)
        self.status = status


def init_submissions(db: sqlite3.Connection) -> None:
    if not any(c["name"] == "add_cards" for c in db.execute("PRAGMA table_info(households)")):
        db.execute("ALTER TABLE households ADD COLUMN add_cards TEXT NOT NULL DEFAULT 'ask'")
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS card_submissions (
            id TEXT PRIMARY KEY,
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            submitted_by TEXT,
            kind TEXT NOT NULL,
            card_id TEXT NOT NULL,
            slug TEXT,
            title TEXT NOT NULL,
            author TEXT NOT NULL DEFAULT '',
            tracks INTEGER NOT NULL DEFAULT 0,
            seconds REAL NOT NULL DEFAULT 0,
            bytes INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL,
            reason TEXT NOT NULL DEFAULT '',
            created_at REAL NOT NULL,
            decided_by TEXT,
            decided_at REAL,
            file_name TEXT,
            track_list TEXT NOT NULL DEFAULT '[]'
        );
        """
    )


# ---------------------------------------------------------------------------
# Who may add, and how
# ---------------------------------------------------------------------------


def family_mode(db: sqlite3.Connection, household_id: str | None) -> str:
    row = db.execute("SELECT add_cards FROM households WHERE id = ?", (household_id or "",)).fetchone()
    return row["add_cards"] if row and row["add_cards"] in MODES else "off"


def placement(db: sqlite3.Connection, household_id: str | None, created_by: str | None) -> str:
    """'admin' when the server admin made it, else the family's mode now; 'off' when the person or family is gone."""
    user = db.execute("SELECT role, is_server_admin, is_active FROM users WHERE id = ?", (created_by or "",)).fetchone()
    if not user or not user["is_active"]:
        return "off"
    if user["is_server_admin"] or user["role"] == "admin":
        return "admin"
    if role_in(db, created_by or "", household_id) not in ADULT_ROLES:
        return "off"
    return family_mode(db, household_id)


def waiting_count(db: sqlite3.Connection, household_id: str) -> int:
    return db.execute(
        "SELECT COUNT(*) FROM card_submissions WHERE household_id = ? AND status IN (?, ?)", (household_id, *PENDING)
    ).fetchone()[0]


def check_room(db: sqlite3.Connection, household_id: str) -> None:
    """Before a download or conversion starts: a family in 'ask' has room for one more, running jobs included."""
    if family_mode(db, household_id) != "ask":
        return
    running = db.execute(
        "SELECT COUNT(*) FROM abs_import_jobs WHERE household_id = ? AND status = 'running'", (household_id,)
    ).fetchone()[0]
    if waiting_count(db, household_id) + running >= MAX_WAITING:
        raise SubmissionError(FULL_MESSAGE)


# ---------------------------------------------------------------------------
# Where the files are
# ---------------------------------------------------------------------------


def root_dir() -> Path:
    return dbmod.DATA_DIR / "card_submissions"


def archive_path(submission_id: str) -> Path:
    return root_dir() / f"{submission_id}.7z"


def listen_dir(submission_id: str) -> Path:
    return root_dir() / "listen" / submission_id


def forget_listening(submission_id: str) -> None:
    with _listen_lock:
        shutil.rmtree(listen_dir(submission_id), ignore_errors=True)


def remove_files(submission_id: str) -> None:
    archive_path(submission_id).unlink(missing_ok=True)
    forget_listening(submission_id)


# ---------------------------------------------------------------------------
# A finished card
# ---------------------------------------------------------------------------


def _insert(db: sqlite3.Connection, **row: Any) -> None:
    names = ", ".join(row)
    marks = ", ".join("?" * len(row))
    db.execute(f"INSERT INTO card_submissions ({names}) VALUES ({marks})", tuple(row.values()))


def _pending_for(db: sqlite3.Connection, household_id: str, card_id: str) -> sqlite3.Row | None:
    return db.execute(
        "SELECT * FROM card_submissions WHERE household_id = ? AND card_id = ? AND status IN (?, ?) LIMIT 1",
        (household_id, card_id, *PENDING),
    ).fetchone()


def pending_id(household_id: str, card_id: str) -> str | None:
    with get_db() as db:
        row = _pending_for(db, household_id, card_id)
    return row["id"] if row else None


def _library_card(slug: str) -> dict[str, Any] | None:
    return next((c for c in archives.build_library() if c["slug"] == slug), None)


def already_in_library(household_id: str, user_id: str, card_id: str, found: dict[str, Any]) -> dict[str, Any]:
    """The rule for a book the library has: a family that sees it gets it, 'auto' shares it, 'ask' asks to have it.
    Returns {status: "created", slug, title} or {status: "waiting", submissionId}. Nothing is copied."""
    slug = found["slug"]
    done = {"status": "created", "slug": slug, "title": found["title"]}
    with get_db() as db:
        if sharing.card_visible(db, household_id, slug, archives.build_library):
            return done
        mode = family_mode(db, household_id)
        if mode == "off":
            raise SubmissionError(OFF_MESSAGE, 403)
        if mode == "auto":
            sharing.share_cards(db, [household_id], [slug])
            return done
        pending = _pending_for(db, household_id, card_id)
        if pending:
            return {"status": "waiting", "submissionId": pending["id"]}
    check = _library_card(slug) or {}
    tracks = [{"n": t["num"], "title": t["title"], "seconds": t.get("duration") or 0} for t in check.get("tracks", [])]
    submission_id = uuid.uuid4().hex[:16]
    with get_db() as db:
        pending = _pending_for(db, household_id, card_id)
        if pending:
            return {"status": "waiting", "submissionId": pending["id"]}
        if waiting_count(db, household_id) >= MAX_WAITING:
            raise SubmissionError(FULL_MESSAGE)
        _insert(
            db, id=submission_id, household_id=household_id, submitted_by=user_id, kind="share", card_id=card_id, slug=slug,
            title=found["title"], author=str((check.get("card") or {}).get("Author") or ""), tracks=len(tracks),
            seconds=sum(t["seconds"] for t in tracks), bytes=0, status="waiting", created_at=time.time(),
            track_list=json.dumps(tracks),
        )
    log_activity("card_submitted", user_id=user_id, client_name="Web", details={"submission": submission_id, "kind": "share"})
    return {"status": "waiting", "submissionId": submission_id}


def _share_new(household_id: str | None, slug: str) -> None:
    with get_db() as db:
        if household_id and db.execute("SELECT 1 FROM households WHERE id = ?", (household_id,)).fetchone():
            sharing.share_cards(db, [household_id], [slug])
        sharing.auto_share(db, [slug])
        db.execute("INSERT OR IGNORE INTO card_first_seen (card_slug, first_seen) VALUES (?, ?)", (slug, time.time()))


def add_finished_card(
    root: Path, final_name: str, card_id: str, *, kind: str, title: str, author: str,
    tracks: list[tuple[int, str, float]], household_id: str | None, created_by: str | None,
    cancel: Callable[[], bool], before_move: Callable[[], None] | None = None,
) -> dict[str, Any]:
    """Takes the written card folder `root` where the family's mode, read now, says: into the library or to the waiting
    folder. Returns {status: "created", slug, bytes} or {status: "waiting", submissionId, bytes}."""
    with get_db() as db:
        mode = placement(db, household_id, created_by)
    if mode == "off":
        raise SubmissionError(OFF_MESSAGE, 403)
    if mode in ("admin", "auto"):
        card, final = cards_create.pack_card(root, final_name, cancel, before_move)
        # The admin's own cards are shared as before: only with households that get new cards automatically.
        _share_new(household_id if mode == "auto" else None, card["slug"])
        return {"status": "created", "slug": card["slug"], "bytes": final.stat().st_size}

    submission_id = uuid.uuid4().hex[:16]
    root_dir().mkdir(parents=True, exist_ok=True)
    part = root_dir() / f".{submission_id}.part"
    target = archive_path(submission_id)
    try:
        cards_create.pack_archive(root, part, cancel)
        size = part.stat().st_size
        part.replace(target)
        with get_db() as db:
            db.execute("BEGIN IMMEDIATE")
            if placement(db, household_id, created_by) == "off":
                raise SubmissionError(OFF_MESSAGE, 403)
            if waiting_count(db, household_id or "") >= MAX_WAITING:
                raise SubmissionError(FULL_MESSAGE)
            _insert(
                db, id=submission_id, household_id=household_id, submitted_by=created_by, kind=kind, card_id=card_id,
                title=title, author=author, tracks=len(tracks), seconds=sum(t[2] for t in tracks), bytes=size,
                status="waiting", created_at=time.time(), file_name=final_name,
                track_list=json.dumps([{"n": n, "title": t, "seconds": s} for n, t, s in tracks]),
            )
    except BaseException:
        part.unlink(missing_ok=True)
        target.unlink(missing_ok=True)
        raise
    log_activity("card_submitted", user_id=created_by, client_name="Web", details={"submission": submission_id, "kind": kind})
    return {"status": "waiting", "submissionId": submission_id, "bytes": size}


# ---------------------------------------------------------------------------
# Views
# ---------------------------------------------------------------------------


def get(db: sqlite3.Connection, submission_id: str) -> sqlite3.Row | None:
    return db.execute("SELECT * FROM card_submissions WHERE id = ?", (submission_id,)).fetchone()


def _base_view(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": row["id"],
        "kind": row["kind"],
        "cardId": row["card_id"],
        "title": row["title"],
        "author": row["author"],
        "tracks": row["tracks"],
        "seconds": row["seconds"],
        "bytes": row["bytes"],
        "status": "waiting" if row["status"] == "deciding" else row["status"],
        "createdAt": row["created_at"],
    }


def family_view(row: sqlite3.Row) -> dict[str, Any]:
    out = {**_base_view(row), "reason": row["reason"], "decidedAt": row["decided_at"], "slug": None}
    if row["status"] == "approved":
        out["slug"] = row["slug"]
    elif row["kind"] == "share":
        # The family cannot see this book yet, so nothing about it is told.
        out.update(title="", author="", tracks=0, seconds=0)
    return out


def family_list(db: sqlite3.Connection, household_id: str) -> list[dict[str, Any]]:
    rows = db.execute(
        "SELECT * FROM card_submissions WHERE household_id = ? ORDER BY created_at DESC, rowid DESC LIMIT ?",
        (household_id, LISTED),
    ).fetchall()
    return [family_view(r) for r in rows]


def cover_path(row: sqlite3.Row) -> Path | None:
    """The card picture: of the library's book for a share request, else unpacked from the waiting archive."""
    if row["kind"] == "share":
        files = archives.CACHE_DIR / (row["slug"] or "") / "files"
        if not row["slug"] or not files.is_dir():
            return None
        return next((p for p in files.rglob("cover_image.*") if p.suffix.lower() in archives.IMAGE_EXTENSIONS), None)
    found = next((f for f in (listen_dir(row["id"]) / f"cover{ext}" for ext in (".jpg", ".png")) if f.is_file()), None)
    if found:
        return found
    return _unpack(
        row["id"],
        lambda members: next(
            (m for m in members if Path(m).stem == "cover_image" and Path(m).suffix.lower() in (".jpg", ".png")), None
        ),
        lambda member: f"cover{Path(member).suffix.lower()}",
    )


def admin_view(db: sqlite3.Connection, row: sqlite3.Row) -> dict[str, Any]:
    family = db.execute("SELECT id, name FROM households WHERE id = ?", (row["household_id"],)).fetchone()
    person = db.execute("SELECT id, username FROM users WHERE id = ?", (row["submitted_by"] or "",)).fetchone()
    return {
        **_base_view(row),
        "slug": row["slug"],
        "household": {"id": family["id"], "name": family["name"]} if family else None,
        "submittedBy": {"id": person["id"], "name": person["username"]} if person else None,
        "trackList": json.loads(row["track_list"]),
        "coverUrl": f"/api/admin/card-submissions/{row['id']}/cover",
    }


# ---------------------------------------------------------------------------
# Listening before a decision
# ---------------------------------------------------------------------------


def _unpack(submission_id: str, pick: Callable[[list[str]], str | None], name: Callable[[str], str]) -> Path | None:
    """One member of a waiting archive, unpacked under the listening folder. The member comes from the archive's own list
    and is written to a name made here. None when the card is no longer waiting or has no such member."""
    source = archive_path(submission_id)
    with _listen_lock:
        with get_db() as db:
            row = get(db, submission_id)
        if not row or row["status"] != "waiting" or not source.is_file():
            return None
        member = pick([m for m in archives.list_7z_members(source) if not m.endswith("/")])
        if member is None:
            return None
        folder = listen_dir(submission_id)
        folder.mkdir(parents=True, exist_ok=True)
        folder.touch()
        dest = folder / name(member)
        if not dest.is_file():
            tmp = folder / f"_tmp_{dest.name}"
            try:
                archives._extract_member(source, member, tmp)
                if tmp.stat().st_size == 0:
                    return None
                if dest.suffix.lower() in (".m4a", ".mp4"):
                    make_faststart(tmp)
                tmp.replace(dest)
            finally:
                tmp.unlink(missing_ok=True)
        return dest


def track_file(row: sqlite3.Row, number: int) -> Path | None:
    track = next((t for t in json.loads(row["track_list"]) if t["n"] == number), None)
    if not track:
        return None
    if row["kind"] == "share":
        found = archives.ensure_audio_extracted(row["slug"], number, prefetch=False)
        return found[2] if found else None
    return _unpack(
        row["id"],
        lambda members: archives.match_audio_member([m for m in members if archives.is_audio_member(m)], number, track["title"]),
        lambda member: f"{number}{Path(member).suffix.lower()}",
    )


# ---------------------------------------------------------------------------
# Deciding
# ---------------------------------------------------------------------------


def _claim(submission_id: str, household_id: str | None = None) -> sqlite3.Row:
    """Marks a waiting submission as being decided, so only one caller acts on it."""
    with get_db() as db:
        row = get(db, submission_id)
        if not row or (household_id is not None and row["household_id"] != household_id):
            raise SubmissionError("Submission not found", 404)
        cur = db.execute("UPDATE card_submissions SET status = 'deciding' WHERE id = ? AND status = 'waiting'", (submission_id,))
        if not cur.rowcount:
            raise SubmissionError("That card has already been decided")
    return row


def _release(submission_id: str) -> None:
    with get_db() as db:
        db.execute("UPDATE card_submissions SET status = 'waiting' WHERE id = ? AND status = 'deciding'", (submission_id,))


def _place(source: Path, final_name: str) -> str:
    """Copies a waiting archive into the library and indexes it; returns the slug. `source` is left as it is."""
    archives.ARCHIVES_DIR.mkdir(parents=True, exist_ok=True)
    final = archives.ARCHIVES_DIR / final_name
    if final.exists():
        final = final.with_name(f"{final.stem}-{uuid.uuid4().hex[:4]}{final.suffix}")
    part = archives.ARCHIVES_DIR / f".create_{uuid.uuid4().hex}.part"
    try:
        shutil.copyfile(source, part)
        part.replace(final)
    finally:
        part.unlink(missing_ok=True)
    try:
        card = archives.index_single_archive(final)
    except Exception:
        card = None
    if not card:
        final.unlink(missing_ok=True)
        raise SubmissionError("The card could not be added to the library", 500)
    return card["slug"]


def approve(submission_id: str, admin_id: str) -> sqlite3.Row:
    from .original_cards import existing_book

    row = _claim(submission_id)
    try:
        placed = False
        if row["kind"] == "share":
            slug = row["slug"]
            if not _library_card(slug):
                raise SubmissionError("That book is no longer in the library")
        else:
            found = existing_book(row["card_id"])
            if found:
                slug = found["slug"]
            else:
                source = archive_path(submission_id)
                if not source.is_file():
                    raise SubmissionError("The waiting copy of this card is missing. Decline it so it can be added again.")
                try:
                    slug = _place(source, row["file_name"] or f"{submission_id}.7z")
                except OSError:
                    raise SubmissionError("The card could not be added to the library", 500) from None
                placed = True
        if placed:
            _share_new(row["household_id"], slug)
        else:
            with get_db() as db:
                if db.execute("SELECT 1 FROM households WHERE id = ?", (row["household_id"],)).fetchone():
                    sharing.share_cards(db, [row["household_id"]], [slug])
        with get_db() as db:
            db.execute(
                "UPDATE card_submissions SET status = 'approved', slug = ?, decided_by = ?, decided_at = ? WHERE id = ?",
                (slug, admin_id, time.time(), submission_id),
            )
            done = get(db, submission_id)
    except BaseException:
        _release(submission_id)
        raise
    remove_files(submission_id)
    # None when the family was deleted meanwhile.
    return done or row


def decline(submission_id: str, admin_id: str, reason: str) -> sqlite3.Row:
    row = _claim(submission_id)
    with get_db() as db:
        db.execute(
            "UPDATE card_submissions SET status = 'declined', reason = ?, decided_by = ?, decided_at = ? WHERE id = ?",
            (reason, admin_id, time.time(), submission_id),
        )
        done = get(db, submission_id)
    remove_files(submission_id)
    return done or row


def withdraw(submission_id: str, household_id: str) -> None:
    _claim(submission_id, household_id)
    with get_db() as db:
        db.execute("DELETE FROM card_submissions WHERE id = ?", (submission_id,))
    remove_files(submission_id)


# ---------------------------------------------------------------------------
# Cleanup
# ---------------------------------------------------------------------------


def cleanup(startup: bool = False, now: float | None = None) -> None:
    """Keeps waiting cards; removes files with no waiting row and old listening copies; declines rows whose file is gone.
    At startup, when nothing runs, a claim left behind goes back to waiting and every listening copy goes."""
    now = now or time.time()
    with get_db() as db:
        if startup:
            db.execute("UPDATE card_submissions SET status = 'waiting' WHERE status = 'deciding'")
        rows = db.execute("SELECT id, kind, status FROM card_submissions WHERE status IN (?, ?)", PENDING).fetchall()
        lost = [r["id"] for r in rows if r["kind"] != "share" and r["status"] == "waiting" and not archive_path(r["id"]).is_file()]
        for submission_id in lost:
            db.execute(
                "UPDATE card_submissions SET status = 'declined', reason = ?, decided_at = ? WHERE id = ? AND status = 'waiting'",
                (LOST_MESSAGE, now, submission_id),
            )
    keep = {f"{r['id']}.7z" for r in rows}
    root = root_dir()
    if not root.is_dir():
        return
    for entry in root.iterdir():
        try:
            if entry.is_file() and entry.name not in keep and (startup or now - entry.stat().st_mtime > ORPHAN_AGE_SECONDS):
                entry.unlink(missing_ok=True)
        except OSError:
            continue
    listening = root / "listen"
    if not listening.is_dir():
        return
    with _listen_lock:
        for folder in listening.iterdir():
            try:
                if startup or now - folder.stat().st_mtime > LISTEN_TTL_SECONDS:
                    shutil.rmtree(folder, ignore_errors=True)
            except OSError:
                continue
