from __future__ import annotations

import asyncio
import json
import re
import shutil
import sqlite3
import subprocess
import threading
import time
import unicodedata
import uuid
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Body, Depends, File, HTTPException, Query, Request, UploadFile, Response
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field, field_validator

from . import abs_cards
from .avatar_photos import avatar_url, delete_avatar
from .archives import build_library, check_upload_contents, index_single_archive, list_7z_members, parse_kv_block, remembered_library
from .parental import CardFilter, approve_card, enforce_rest, get_rules, parse_hhmm, pending_approvals
from .sharing import auto_share, household_cards
from .auth import (
    create_access_token,
    end_household_sessions,
    get_client_ip,
    is_https,
    refuse_token,
    require_admin,
    require_admin_or_household_adult,
    require_session_admin,
    require_session_admin_or_household_adult,
    require_user,
)
from .cast import list_devices
from .chapters import chapter_marks, finished_at, to_stored, wants_chapters
from .clients import identify_client
from .config import AUTH_COOKIE_NAME, ARCHIVES_DIR, STREAM_STALE_SECONDS
from .db import get_db, hash_secret, log_activity
from .home_devices import carry_ties
from .households import (
    begin_write,
    clean_password,
    clean_pin,
    clean_username,
    ensure_name_free,
    family_names,
    household_ids_of,
    member_ids,
    memberships,
    unusable_password_hash,
)
from .limits import MAX_TEXT, MAX_TRACK, seconds
from .player_layout import get_layout, set_layout
from .plays import record_listen
from .routes_family import revoke_user_devices
from .routes_analytics import _client_label as client_label

router = APIRouter(tags=["admin-and-streams"])


def read_card_meta(archive_path: Path) -> dict[str, str]:
    """Read card.txt fields from a .7z without extracting the whole archive."""
    try:
        members = [m for m in list_7z_members(archive_path) if m.replace("\\", "/").split("/")[-1] == "card.txt"]
        if not members:
            return {}
        member = min(members, key=lambda m: m.count("/"))
        proc = subprocess.run(
            ["bsdtar", "-xOf", str(archive_path), "--", member],
            capture_output=True,
        )
        if proc.returncode != 0:
            return {}
        return parse_kv_block(proc.stdout.decode("utf-8", errors="replace"))
    except Exception:
        return {}


def safe_archive_name(orig_name: str, meta: dict[str, str]) -> str:
    """Keep the uploaded name when it is meaningful; otherwise build one from the card."""
    card_id = (meta.get("CardID") or "").strip()
    stem = Path(orig_name).stem
    generic = stem.lower() in {"file", "download", "archive", "card", "upload"}
    if not generic:
        return orig_name
    title = re.sub(r"[\\/:*?\"<>|]+", " ", meta.get("Title") or stem).strip() or stem
    category = re.sub(r"[\\/:*?\"<>|]+", " ", meta.get("Category") or "").strip()
    prefix = f"{category} - " if category else ""
    suffix = f"[{card_id}]" if card_id else ""
    return f"{prefix}{title}{suffix}.7z"[:200]


# Held from the check for a duplicate until the archive is in place, so two uploads can't take the same name.
_UPLOAD_LOCK = threading.Lock()


def process_uploaded_archive(tmp_path: Path, orig_name: str, admin: dict[str, Any], ip: str) -> dict[str, Any]:
    """Validate, de-duplicate and index one fully received archive at tmp_path."""
    try:
        # Before anything is unpacked: a small archive can hold far more than the disk.
        check_upload_contents(tmp_path)

        meta = read_card_meta(tmp_path)
        card_id = (meta.get("CardID") or "").strip() or None
        with _UPLOAD_LOCK:
            # Cards from Audiobookshelf have no archive to be a duplicate of.
            existing = next(
                (c for c in build_library() if c.get("archiveName") and (c.get("card", {}).get("CardID") or "").strip() == card_id),
                None,
            ) if card_id else None
            if existing:
                tmp_path.unlink(missing_ok=True)
                print(f"[upload] skipped {orig_name!r}: matched {existing.get('archiveName')!r} by CardID {card_id}")
                return {
                    "filename": orig_name,
                    "ok": True,
                    "skipped": True,
                    "reason": "Already in library",
                    "cardId": card_id,
                    "matchedBy": "cardId",
                    "existingArchive": existing.get("archiveName"),
                    "slug": existing["slug"],
                    "title": existing.get("card", {}).get("Title"),
                }

            final_name = safe_archive_name(orig_name, meta)
            final_path = ARCHIVES_DIR / final_name
            if final_path.exists():
                # Another card's archive has this name: never replace it.
                final_name = f"{Path(final_name).stem[:200]}-{uuid.uuid4().hex[:6]}.7z"
                final_path = ARCHIVES_DIR / final_name
            shutil.move(str(tmp_path), str(final_path))
        card = index_single_archive(final_path)
        if card:
            # A new card goes straight to the households that get new cards automatically.
            with get_db() as db:
                auto_share(db, [card["slug"]])
        log_activity(
            "upload_7z",
            user_id=admin["id"],
            username=admin["username"],
            card_slug=card["slug"] if card else None,
            card_title=card["card"].get("Title") if card else final_name,
            client_name="Web",
            ip_address=ip,
            details={"filename": final_name, "bytes": final_path.stat().st_size},
        )
        if card:
            from .ai_suggest import queue_upload

            queue_upload(card["slug"])
        return {
            "filename": orig_name,
            "savedAs": final_name,
            "ok": True,
            "slug": card["slug"] if card else None,
            "title": card["card"].get("Title") if card else final_name,
        }
    except Exception as exc:
        tmp_path.unlink(missing_ok=True)
        return {"filename": orig_name, "ok": False, "error": str(exc)}


class HeartbeatRequest(BaseModel):
    session_id: str = Field(max_length=200)
    card_slug: str = Field(max_length=300)
    card_title: str = ""
    track_num: int = 1
    track_title: str = ""
    position_sec: float = 0
    duration_sec: float = 0
    state: str = "playing"
    client_name: str = "Web"
    device_id: str = ""

    @field_validator("card_title", "track_title", "client_name", "device_id")
    @classmethod
    def _cut(cls, value: str) -> str:
        return value[:MAX_TEXT]

    @field_validator("state")
    @classmethod
    def _short_state(cls, value: str) -> str:
        return value[:20]


class StopStreamRequest(BaseModel):
    session_id: str


class CreateUserRequest(BaseModel):
    username: str
    password: str = ""
    role: str = "kid"
    parent_pin: str | None = None
    max_volume: int = 100
    avatar: str | None = None
    color: str | None = None
    household_id: str | None = None


class UpdateUserRequest(BaseModel):
    username: str | None = None
    password: str | None = None
    role: str | None = None
    parent_pin: str | None = None
    max_volume: int | None = None
    is_active: bool | None = None
    avatar: str | None = None
    color: str | None = None
    quiet_start: str | None = None
    quiet_end: str | None = None
    daily_limit_minutes: int | None = None
    require_approval: bool | None = None


def clean_rules(body: UpdateUserRequest) -> dict[str, Any]:
    """Validated parent-control columns for the fields the request actually set."""
    sent = body.model_fields_set
    out: dict[str, Any] = {}
    for key in ("quiet_start", "quiet_end"):
        if key in sent:
            value = (getattr(body, key) or "").strip()
            if value and parse_hhmm(value) is None:
                raise HTTPException(status_code=400, detail="Quiet hours must look like 19:30")
            out[key] = f"{parse_hhmm(value) // 60:02d}:{parse_hhmm(value) % 60:02d}" if value else None
    if "daily_limit_minutes" in sent:
        limit = body.daily_limit_minutes
        if limit is not None and not 1 <= limit <= 1440:
            raise HTTPException(status_code=400, detail="Daily limit must be between 1 and 1440 minutes")
        out["daily_limit_minutes"] = limit
    return out


AVATAR_SYMBOLS = 3


def first_symbols(text: str, limit: int = AVATAR_SYMBOLS) -> str:
    """The first few symbols as a person counts them: a family, a flag or a thumb with a skin tone is one."""
    out: list[str] = []
    flags = 0  # flag letters in a row: two make one flag
    for ch in text:
        flag = "\U0001f1e6" <= ch <= "\U0001f1ff"
        joins = bool(out) and (
            ch == "\u200d"
            or out[-1].endswith("\u200d")
            or unicodedata.category(ch).startswith("M")  # accents, and the marks that pick an emoji's style
            or "\U0001f3fb" <= ch <= "\U0001f3ff"  # skin tones
            or "\U000e0020" <= ch <= "\U000e007f"  # the hidden letters of England's flag and the like
            or (flag and flags % 2 == 1)
        )
        flags = flags + 1 if flag else 0
        if joins:
            out[-1] += ch
        elif len(out) == limit:
            break
        else:
            out.append(ch)
    return "".join(out)


def clean_look(avatar: str | None, color: str | None) -> tuple[str | None, str | None]:
    """Cut an avatar to the three emoji or letters its circle has room for, and check a colour is #rrggbb; empty means none."""
    avatar = "".join((avatar or "").split())
    color = (color or "").strip()
    if len(avatar) > 100:
        raise HTTPException(status_code=400, detail="A picture can be up to 3 emoji")
    # Cut, not refused: older apps send up to 8 characters with every save.
    avatar = first_symbols(avatar)
    if len(avatar) > 40:
        raise HTTPException(status_code=400, detail="A picture can be up to 3 emoji")
    if color and not re.fullmatch(r"#[0-9a-fA-F]{6}", color):
        raise HTTPException(status_code=400, detail="Color must look like #7c3aed")
    return avatar or None, color or None


def reap_stale_streams() -> None:
    cutoff = time.time() - STREAM_STALE_SECONDS
    with get_db() as db:
        db.execute("DELETE FROM active_streams WHERE last_heartbeat_at < ?", (cutoff,))


def get_active_streams_list() -> list[dict[str, Any]]:
    reap_stale_streams()
    with get_db() as db:
        rows = db.execute(
            "SELECT * FROM active_streams ORDER BY last_heartbeat_at DESC"
        ).fetchall()
        families = family_names(db)
    # Server admin only (both callers): the same name can belong to people in different families.
    return [{**dict(r), "families": families.get(r["user_id"], [])} for r in rows]


@router.post("/api/streams/heartbeat")
def stream_heartbeat(body: HeartbeatRequest, request: Request, user: dict[str, Any] = Depends(require_user)):
    position, duration = seconds(body.position_sec), seconds(body.duration_sec)
    if position is None or duration is None or not 0 <= body.track_num <= MAX_TRACK:
        # Said here, not by a validator: an error that repeats an infinite number can't be sent as JSON.
        raise HTTPException(status_code=422, detail="That position is not valid")
    body.position_sec, body.duration_sec = position, duration
    if body.state == "playing":
        enforce_rest(user)
    flt = CardFilter(user, all_access=bool(user.get("parent_unlocked")))
    if not flt.is_shared(body.card_slug):
        # A card the household has not been given looks missing.
        raise HTTPException(status_code=404, detail="Card not found")
    if flt.only is not None and body.card_slug not in flt.only:
        # A locked or curated child can only report on books they may play.
        raise HTTPException(
            status_code=403, detail="Locked to one audiobook" if flt.mode == "story_lock" else "Not on your shelf"
        )
    # Looked up once, and only when needed: finding a card scans the library.
    card = None
    if flt.age_limited or wants_chapters(request):
        from .archives import get_card_by_slug

        card = get_card_by_slug(body.card_slug)
    # A book outside the child's age range looks missing here too. This is judged before this report is saved, so the
    # one that finishes an outgrown book still gets through.
    if flt.age_limited and (not card or not flt.allows(card)):
        raise HTTPException(status_code=404, detail="Card not found")
    if wants_chapters(request):
        # A chapter-mode client reports (chapter, seconds into it); store (file track, seconds into the file).
        if card and chapter_marks(card):
            stored = to_stored(card, body.track_num, body.position_sec)
            if stored is None:
                raise HTTPException(status_code=400, detail="Unknown chapter")
            body.track_num, body.position_sec = stored
            body.duration_sec = float(card["tracks"][0].get("duration") or body.duration_sec)
    now = time.time()
    ip = get_client_ip(request)
    client_name, device_name = identify_client(request, body.session_id)
    with get_db() as db:
        existing = db.execute(
            "SELECT user_id, started_at, last_heartbeat_at, state, card_slug, track_num FROM active_streams WHERE session_id = ?",
            (body.session_id,),
        ).fetchone()
        if existing and existing["user_id"] != user["id"]:
            # A session id belongs to the person who started it; nobody else can overwrite or take it over.
            raise HTTPException(status_code=409, detail="That session belongs to someone else")
        started_at = existing["started_at"] if existing else now
        delta_sec = 0.0
        if existing and existing["state"] == "playing":
            delta_sec = max(0.0, min(20.0, now - float(existing["last_heartbeat_at"])))

        db.execute(
            """
            INSERT OR REPLACE INTO active_streams
            (session_id, user_id, username, card_slug, card_title, track_num, track_title, client_name, device_id, ip_address, position_sec, duration_sec, state, started_at, last_heartbeat_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                body.session_id,
                user["id"],
                user["username"],
                body.card_slug,
                body.card_title,
                body.track_num,
                body.track_title,
                client_name,
                device_name,
                ip,
                body.position_sec,
                body.duration_sec,
                body.state,
                started_at,
                now,
            ),
        )
        db.execute(
            """
            INSERT OR REPLACE INTO playback_progress
            (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            (
                user["id"],
                body.card_slug,
                body.track_num,
                body.position_sec,
                body.duration_sec,
                int(finished_at(card or abs_cards.rearranged_card(db, body.card_slug), body.position_sec, body.duration_sec))
                if body.duration_sec > 0 else 0,
                now,
            ),
        )
        if body.state == "playing" or delta_sec > 0:
            record_listen(
                db,
                user=user,
                session_key=body.session_id,
                card_slug=body.card_slug,
                card_title=body.card_title,
                track_num=body.track_num,
                client_name=client_name,
                device_name=device_name,
                ip_address=ip,
                listen_sec=delta_sec,
                now=now,
            )
    return {"ok": True}


@router.post("/api/streams/stop")
def stream_stop(body: StopStreamRequest, user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        db.execute(
            "DELETE FROM active_streams WHERE session_id = ? AND user_id = ?",
            (body.session_id, user["id"]),
        )
    return {"ok": True}


@router.get("/api/stats")
def get_stats(scope: str = Query(default="me"), user: dict[str, Any] = Depends(require_user)):
    is_admin = user.get("role") == "admin"
    all_users = is_admin and scope == "all"
    cards_by_slug = {c["slug"]: c for c in CardFilter(user).apply(build_library())}

    with get_db() as db:
        if all_users:
            totals = db.execute(
                "SELECT COALESCE(SUM(play_count), 0) AS plays, COALESCE(SUM(total_listen_sec), 0) AS secs FROM listening_stats"
            ).fetchone()
            most_played_rows = db.execute(
                """
                SELECT card_slug, MAX(card_title) AS card_title, SUM(play_count) AS play_count,
                       SUM(total_listen_sec) AS total_listen_sec, MAX(last_played_at) AS last_played_at
                FROM listening_stats
                GROUP BY card_slug
                ORDER BY total_listen_sec DESC, play_count DESC
                LIMIT 10
                """
            ).fetchall()
            by_user_rows = db.execute(
                """
                SELECT u.id AS user_id, u.username, COALESCE(SUM(ls.play_count), 0) AS play_count,
                       COALESCE(SUM(ls.total_listen_sec), 0) AS total_listen_sec
                FROM users u
                LEFT JOIN listening_stats ls ON ls.user_id = u.id
                GROUP BY u.id, u.username
                ORDER BY total_listen_sec DESC
                """
            ).fetchall()
        else:
            totals = db.execute(
                "SELECT COALESCE(SUM(play_count), 0) AS plays, COALESCE(SUM(total_listen_sec), 0) AS secs FROM listening_stats WHERE user_id = ?",
                (user["id"],),
            ).fetchone()
            most_played_rows = db.execute(
                """
                SELECT card_slug, card_title, play_count, total_listen_sec, last_played_at
                FROM listening_stats
                WHERE user_id = ?
                ORDER BY total_listen_sec DESC, play_count DESC
                LIMIT 10
                """,
                (user["id"],),
            ).fetchall()
            by_user_rows = []
        families = family_names(db) if all_users else {}

        continue_rows = db.execute(
            """
            SELECT card_slug, track_num, position_sec, total_sec, updated_at
            FROM playback_progress
            WHERE user_id = ? AND is_finished = 0 AND position_sec > 0
            ORDER BY updated_at DESC
            LIMIT 10
            """,
            (user["id"],),
        ).fetchall()

    most_played = []
    for r in most_played_rows:
        c = cards_by_slug.get(r["card_slug"])
        most_played.append(
            {
                "card_slug": r["card_slug"],
                "card_title": c["card"].get("Title") if c else r["card_title"],
                "cover_url": c.get("coverUrl") if c else None,
                "play_count": r["play_count"],
                "total_listen_sec": r["total_listen_sec"],
                "last_played_at": r["last_played_at"],
            }
        )

    continue_listening = []
    for r in continue_rows:
        c = cards_by_slug.get(r["card_slug"])
        if not c:
            continue
        continue_listening.append(
            {
                "card_slug": r["card_slug"],
                "card_title": c["card"].get("Title"),
                "cover_url": c.get("coverUrl"),
                "track_num": r["track_num"],
                "position_sec": r["position_sec"],
                "total_sec": r["total_sec"],
                "updated_at": r["updated_at"],
            }
        )

    return {
        "totalPlays": totals["plays"] if totals else 0,
        "totalListenSec": totals["secs"] if totals else 0,
        "mostPlayed": most_played,
        "byUser": [{**dict(r), "families": families.get(r["user_id"], [])} for r in by_user_rows],
        "continueListening": continue_listening,
    }


@router.get("/api/admin/streams")
def admin_streams(admin: dict[str, Any] = Depends(require_admin)):
    return {"streams": get_active_streams_list()}


@router.get("/api/admin/streams/live")
async def admin_streams_sse(request: Request, admin: dict[str, Any] = Depends(require_admin)):
    async def event_gen():
        last_payload = None
        while True:
            if await request.is_disconnected():
                break
            streams = get_active_streams_list()
            payload = json.dumps({"streams": streams, "ts": time.time()})
            if payload != last_payload:
                yield f"data: {payload}\n\n"
                last_payload = payload
            else:
                yield ": keepalive\n\n"
            await asyncio.sleep(2.0)

    return StreamingResponse(
        event_gen(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
        },
    )


@router.get("/api/admin/logs")
def admin_logs(
    event_type: str | None = Query(default=None),
    username: str | None = Query(default=None),
    user_id: str | None = Query(default=None),
    limit: int = Query(default=150, le=1000),
    admin: dict[str, Any] = Depends(require_admin),
):
    clauses = []
    params: list[Any] = []
    if event_type:
        clauses.append("event_type = ?")
        params.append(event_type)
    if username:
        clauses.append("username = ?")
        params.append(username)
    if user_id:
        # Names can be shared between families; an id picks one person.
        clauses.append("user_id = ?")
        params.append(user_id)
    where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    params.append(limit)

    with get_db() as db:
        rows = db.execute(
            f"SELECT * FROM activity_logs {where} ORDER BY timestamp DESC LIMIT ?",
            params,
        ).fetchall()
        people = {r["id"]: dict(r) for r in db.execute("SELECT id, username, avatar, color FROM users").fetchall()}
        families = family_names(db)
    slugs = {c["slug"] for c in build_library()}
    # The log outlives accounts and cards, so say which ones can still be opened.
    logs = []
    for r in rows:
        person = people.get(r["user_id"])
        log = {**dict(r), "user_exists": person is not None, "card_exists": r["card_slug"] in slugs, "families": families.get(r["user_id"], [])}
        if person:
            # Some background jobs log only the account's id.
            log["username"] = log["username"] or person["username"]
            log.update(avatar=person["avatar"], color=person["color"], avatarUrl=avatar_url(person["id"]))
        logs.append(log)
    return {"logs": logs}


@router.get("/api/admin/users")
def admin_list_users(admin: dict[str, Any] = Depends(require_admin_or_household_adult)):
    """The server admin sees every account; a household adult sees only their household's people, with usage for themselves and the children."""
    with get_db() as db:
        users = [
            dict(r)
            for r in db.execute(
                "SELECT id, username, role, max_volume, is_active, created_at, avatar, color, quiet_start, quiet_end, daily_limit_minutes, require_approval, (parent_pin_hash IS NOT NULL) AS has_pin, is_server_admin FROM users ORDER BY created_at ASC"
            ).fetchall()
        ]
        if not admin.get("server_admin"):
            mine = member_ids(db, admin["household_id"])
            users = [u for u in users if u["id"] in mine]
            # Usage stays private to its person: a parent sees their own and their children's, not another adult's.
            visible = member_ids(db, admin["household_id"], roles=("kid",)) | {admin["id"]}
        else:
            visible = None
        for u in users:
            u["avatarUrl"] = avatar_url(u["id"])
            u["server_admin"] = bool(u.pop("is_server_admin")) or u["role"] == "admin"
            u["households"] = memberships(db, u["id"])
            if not admin.get("server_admin"):
                # An adult can belong to other households; their names stay private to those households.
                u["households"] = [h for h in u["households"] if h["id"] == admin.get("household_id")]
            here = next((h for h in u["households"] if h["id"] == admin.get("household_id")), None)
            u["household_role"] = here["role"] if here else None
            if admin.get("server_admin"):
                # Server admin only: the same name can belong to people in different families.
                u["families"] = [h["name"] for h in u["households"]]
        # Everything that shows an account was used, newest first per account.
        seen = db.execute(
            """
            SELECT user_id, ts, client_name, ip_address, imported FROM (
                SELECT user_id, timestamp AS ts, client_name, ip_address, 1 AS imported
                    FROM activity_logs WHERE user_id IS NOT NULL AND event_type != 'login_failed'
                UNION ALL
                SELECT user_id, last_at, client_name, ip_address, estimated FROM play_sessions
                UNION ALL
                SELECT user_id, last_heartbeat_at, client_name, ip_address, 0 FROM active_streams
            ) ORDER BY ts DESC
            """
        ).fetchall()
        totals = {
            r["user_id"]: r
            for r in db.execute(
                "SELECT user_id, COUNT(*) AS plays, SUM(listen_sec) AS listen_sec FROM play_sessions GROUP BY user_id"
            ).fetchall()
        }
        # Failed sign-ins are counted per account. Older ones were logged by name only; those count for a name
        # only while a single account goes by it, as with shared names nobody can tell whose guess it was.
        failed: dict[str, int] = {}
        failed_by_name: dict[str, int] = {}
        for r in db.execute(
            "SELECT user_id, LOWER(username) AS name, COUNT(*) AS n FROM activity_logs "
            "WHERE event_type = 'login_failed' AND timestamp >= ? GROUP BY user_id, LOWER(username)",
            (time.time() - 7 * 86400,),
        ).fetchall():
            if r["user_id"]:
                failed[r["user_id"]] = failed.get(r["user_id"], 0) + r["n"]
            else:
                failed_by_name[r["name"]] = failed_by_name.get(r["name"], 0) + r["n"]
        name_counts = {
            r["name"]: r["n"] for r in db.execute("SELECT LOWER(username) AS name, COUNT(*) AS n FROM users GROUP BY LOWER(username)")
        }

    latest: dict[str, dict[str, Any]] = {}
    apps: dict[str, list[str]] = {}
    for r in seen:
        # Older rows said "Web" for the Android app too, so those name no app.
        label = client_label(r["client_name"], imported=bool(r["imported"]))
        known = label not in ("Unknown", "Not recorded")
        if r["user_id"] not in latest:
            latest[r["user_id"]] = {"lastSeenAt": r["ts"], "lastSeenApp": label if known else None, "lastSeenIp": r["ip_address"] or None}
        if known and label not in apps.setdefault(r["user_id"], []):
            apps[r["user_id"]].append(label)

    for u in users:
        if visible is not None and u["id"] not in visible:
            u.update(lastSeenAt=None, lastSeenApp=None, lastSeenIp=None, apps=None, plays=None, listenSec=None, failedLogins7d=None)
            continue
        t = totals.get(u["id"])
        u.update(latest.get(u["id"], {"lastSeenAt": None, "lastSeenApp": None, "lastSeenIp": None}))
        u["apps"] = apps.get(u["id"], [])
        u["plays"] = t["plays"] if t else 0
        u["listenSec"] = t["listen_sec"] if t else 0.0
        by_name = failed_by_name.get(u["username"].lower(), 0) if name_counts.get(u["username"].lower()) == 1 else 0
        u["failedLogins7d"] = failed.get(u["id"], 0) + by_name
    return {"users": users}


@router.post("/api/admin/users")
def admin_create_user(body: CreateUserRequest, admin: dict[str, Any] = Depends(require_session_admin_or_household_adult)):
    """The server admin creates any account; a household owner adds children to their household."""
    server_admin = bool(admin.get("server_admin"))
    uname = clean_username(body.username)
    if body.role not in ("admin", "kid"):
        raise HTTPException(status_code=400, detail="Role must be 'admin' or 'kid'")
    if not server_admin:
        if admin.get("household_role") != "owner":
            raise HTTPException(status_code=403, detail="Only the family owner can add people")
        if body.role != "kid":
            raise HTTPException(status_code=403, detail="Only children can be added here; invite parents with a link")
    household_id = body.household_id if server_admin and body.household_id else admin.get("household_id")
    if body.role == "kid" and not household_id:
        raise HTTPException(status_code=400, detail="A child needs a family")
    if household_id and server_admin:
        with get_db() as db:
            if not db.execute("SELECT 1 FROM households WHERE id = ?", (household_id,)).fetchone():
                raise HTTPException(status_code=404, detail="Family not found")
    # Children sign in from the picker; only the server admin may still give one a password.
    if body.role == "kid" and not (server_admin and body.password):
        password_hash = unusable_password_hash()
    elif not body.password:
        raise HTTPException(status_code=400, detail="Username and password are required")
    else:
        password_hash = hash_secret(clean_password(body.password, uname))

    uid = f"usr-{uuid.uuid4().hex[:10]}"
    pin_hash = hash_secret(clean_pin(body.parent_pin)) if body.parent_pin else None
    max_vol = max(10, min(100, body.max_volume))
    avatar, color = clean_look(body.avatar, body.color)

    with get_db() as db:
        # The name is unique among the people of the family it joins (or among accounts without one); the
        # check and the insert share one lock because the database does not enforce it.
        begin_write(db)
        ensure_name_free(db, uname, [household_id] if household_id else [])
        db.execute(
            """
            INSERT INTO users (id, username, password_hash, role, parent_pin_hash, max_volume, is_active, created_at, avatar, color, is_server_admin)
            VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?)
            """,
            (uid, uname, password_hash, body.role, pin_hash, max_vol, time.time(), avatar, color, 1 if body.role == "admin" else 0),
        )
        if household_id:
            db.execute(
                "INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, ?)",
                (household_id, uid, "kid" if body.role == "kid" else "parent", time.time()),
            )

    return {"id": uid, "username": uname, "role": body.role, "max_volume": max_vol, "household_id": household_id}


@router.patch("/api/admin/users/{user_id}")
def admin_update_user(
    user_id: str,
    body: UpdateUserRequest,
    request: Request,
    response: Response,
    admin: dict[str, Any] = Depends(require_admin_or_household_adult),
):
    if body.password or any(
        getattr(body, field) is not None for field in ("username", "role", "parent_pin", "is_active")
    ):
        # Credentials, names, roles and who is active are account-level: not for an API token.
        refuse_token(admin)
    if user_id == admin["id"]:
        # Your own password and PIN are changed where the current one is asked for.
        if body.password:
            raise HTTPException(
                status_code=400, detail="Change your own password in Settings, where you confirm the current one."
            )
        # A server admin in no family has no Account page to do that on, so they still set it here.
        if body.parent_pin is not None and admin.get("parent_pin_hash") and admin.get("household_id"):
            raise HTTPException(
                status_code=400, detail="Change your own PIN under Family, Account, where you confirm the current one."
            )
    if not admin.get("server_admin"):
        # A parent manages the children of their own household and nobody else.
        with get_db() as db:
            target = db.execute(
                "SELECT role FROM household_members WHERE household_id = ? AND user_id = ?",
                (admin["household_id"], user_id),
            ).fetchone()
        if not target:
            raise HTTPException(status_code=404, detail="User not found")
        if target["role"] != "kid":
            raise HTTPException(status_code=403, detail="Parents can only change children")
        if body.role is not None or body.password:
            raise HTTPException(status_code=403, detail="Children sign in from the profile picker")
    if user_id == admin["id"] and (body.role == "kid" or body.is_active is False):
        raise HTTPException(status_code=400, detail="You can't remove your own admin access")
    if body.role is not None and body.role not in ("admin", "kid"):
        raise HTTPException(status_code=400, detail="Role must be 'admin' or 'kid'")

    updates = []
    params: list[Any] = []
    if body.username is not None:
        uname = clean_username(body.username)
        updates.append("username = ?")
        params.append(uname)
    if body.password:
        with get_db() as db:
            row = db.execute("SELECT username FROM users WHERE id = ?", (user_id,)).fetchone()
        name = body.username if body.username is not None else (row["username"] if row else None)
        updates.append("password_hash = ?")
        params.append(hash_secret(clean_password(body.password, name)))
    if body.role is not None:
        updates.append("role = ?")
        params.append(body.role)
        updates.append("is_server_admin = ?")
        params.append(1 if body.role == "admin" else 0)
    if body.parent_pin is not None:
        updates.append("parent_pin_hash = ?")
        params.append(hash_secret(clean_pin(body.parent_pin)) if body.parent_pin else None)
    if body.max_volume is not None:
        updates.append("max_volume = ?")
        params.append(max(10, min(100, body.max_volume)))
    if body.is_active is not None:
        updates.append("is_active = ?")
        params.append(1 if body.is_active else 0)
    if body.avatar is not None or body.color is not None:
        avatar, color = clean_look(body.avatar, body.color)
        if body.avatar is not None:
            updates.append("avatar = ?")
            params.append(avatar)
        if body.color is not None:
            updates.append("color = ?")
            params.append(color)

    rules = clean_rules(body)
    if rules or body.require_approval is not None:
        with get_db() as db:
            current = get_rules(db, user_id)
        if not current:
            raise HTTPException(status_code=404, detail="User not found")
        start = rules.get("quiet_start", current["quiet_start"])
        end = rules.get("quiet_end", current["quiet_end"])
        if bool(start) != bool(end):
            raise HTTPException(status_code=400, detail="Set both a start and an end for quiet hours, or neither")
        for key, value in rules.items():
            updates.append(f"{key} = ?")
            params.append(value)
        if body.require_approval is not None:
            updates.append("require_approval = ?")
            params.append(1 if body.require_approval else 0)
            if body.require_approval and not current["require_approval"]:
                # Cards already in the library stay visible; only newer ones need approval.
                updates.append("approval_since = ?")
                params.append(time.time())
            elif not body.require_approval:
                updates.append("approval_since = NULL")

    if not updates:
        return {"ok": True}

    params.append(user_id)
    with get_db() as db:
        # Check and write under one lock: the database no longer keeps names apart.
        begin_write(db)
        if body.username is not None:
            ensure_name_free(db, uname, household_ids_of(db, user_id), user_id)
        cur = db.execute(f"UPDATE users SET {', '.join(updates)} WHERE id = ?", params)
    if cur.rowcount == 0:
        raise HTTPException(status_code=404, detail="User not found")
    if body.role is not None:
        _sync_household_role(user_id, body.role)
    if body.password or body.is_active is False:
        _sign_out_everywhere(user_id)
        if body.is_active is False:
            # A deactivated person's home devices stop working in every family they set them up in.
            revoke_user_devices(user_id)
        # Changing your own password keeps this browser signed in.
        if user_id == admin["id"] and request.cookies.get(AUTH_COOKIE_NAME):
            sid = uuid.uuid4().hex
            # Still the same browser: removing the home device it is ends this sign-in as it would have the old one.
            carry_ties(admin.get("session_key"), sid)
            response.set_cookie(
                key=AUTH_COOKIE_NAME,
                value=create_access_token(user_id, admin["username"], admin["role"], sid, admin.get("household_id")),
                httponly=True,
                samesite="lax",
                secure=is_https(request),
                max_age=30 * 24 * 3600,
            )
    return {"ok": True}


def _pick_card(card: dict[str, Any]) -> dict[str, Any]:
    """The parts of a card that choosing a child's books needs, shaped as in the library list."""
    meta = card.get("card") or {}
    return {
        "slug": card["slug"],
        "archiveName": card.get("archiveName") or "",
        "coverUrl": card.get("coverUrl") or "",
        "thumbUrl": card.get("thumbUrl"),
        "card": {k: meta[k] for k in ("Title", "Author", "AgeRange") if meta.get(k)},
        "tracks": [{"num": t.get("num")} for t in card.get("tracks") or []],
    }


@router.get("/api/admin/users/{user_id}/options")
def admin_account_options(user_id: str, admin: dict[str, Any] = Depends(require_session_admin)):
    """What the page of one account needs besides the account: its player layout and, for a child, what their family has."""
    with get_db() as db:
        if not db.execute("SELECT 1 FROM users WHERE id = ?", (user_id,)).fetchone():
            raise HTTPException(status_code=404, detail="User not found")
        layout = get_layout(db, user_id)
        home = next((h for h in memberships(db, user_id) if h["role"] == "kid"), None)
        if not home:
            return {"playerLayout": layout, "family": None}
        return {
            "playerLayout": layout,
            "family": {
                "name": home["name"],
                "castDevices": list_devices(db, home["id"]),
                "cards": [_pick_card(c) for c in household_cards(db, home["id"], build_library())],
            },
        }


@router.put("/api/admin/users/{user_id}/player-layout")
def admin_put_player_layout(user_id: str, body: dict[str, Any] = Body(...), admin: dict[str, Any] = Depends(require_session_admin)):
    with get_db() as db:
        if not db.execute("SELECT 1 FROM users WHERE id = ?", (user_id,)).fetchone():
            raise HTTPException(status_code=404, detail="User not found")
        return set_layout(db, user_id, body)


@router.get("/api/admin/approvals")
def admin_approvals(admin: dict[str, Any] = Depends(require_admin_or_household_adult)):
    """Approvals are per household: only that household's children and decisions count."""
    hid = admin.get("household_id")
    with get_db() as db:
        kids = (
            db.execute(
                """
                SELECT COUNT(*) AS n FROM users u
                JOIN household_members m ON m.user_id = u.id AND m.household_id = ? AND m.role = 'kid'
                WHERE u.require_approval = 1 AND u.is_active = 1
                """,
                (hid,),
            ).fetchone()["n"]
            if hid
            else 0
        )
        return {"kids": kids, "cards": pending_approvals(db, remembered_library(), hid)}


@router.post("/api/admin/approvals/{slug}")
def admin_approve_card(slug: str, admin: dict[str, Any] = Depends(require_admin_or_household_adult)):
    if not admin.get("household_id"):
        raise HTTPException(status_code=403, detail="Not in a family")
    with get_db() as db:
        visible = {c["slug"] for c in household_cards(db, admin["household_id"], remembered_library())}
    if slug not in visible:
        raise HTTPException(status_code=404, detail="Card not found")
    with get_db() as db:
        approve_card(db, admin["household_id"], slug, admin["id"])
    return {"ok": True}


@router.post("/api/admin/approvals")
def admin_approve_all(admin: dict[str, Any] = Depends(require_admin_or_household_adult)):
    if not admin.get("household_id"):
        raise HTTPException(status_code=403, detail="Not in a family")
    with get_db() as db:
        pending = pending_approvals(db, remembered_library(), admin["household_id"])
        for c in pending:
            approve_card(db, admin["household_id"], c["slug"], admin["id"])
    return {"ok": True, "approved": len(pending)}


def _sync_household_role(user_id: str, role: str) -> None:
    """Keep memberships in step when the server admin turns an account into an admin or a child."""
    with get_db() as db:
        rows = memberships(db, user_id)
        if role == "admin":
            db.execute("UPDATE household_members SET role = 'parent' WHERE user_id = ? AND role = 'kid'", (user_id,))
        elif rows:
            if any(r["role"] == "owner" for r in rows):
                return
            # A child lives in exactly one household.
            for extra in rows[1:]:
                db.execute("DELETE FROM household_members WHERE household_id = ? AND user_id = ?", (extra["id"], user_id))
            db.execute("UPDATE household_members SET role = 'kid' WHERE user_id = ?", (user_id,))


def _sign_out_everywhere(user_id: str) -> None:
    with get_db() as db:
        db.execute("UPDATE users SET token_version = token_version + 1 WHERE id = ?", (user_id,))
        for table in ("api_tokens", "abs_sessions", "active_streams"):
            db.execute(f"DELETE FROM {table} WHERE user_id = ?", (user_id,))


@router.delete("/api/admin/users/{user_id}")
def admin_delete_user(user_id: str, admin: dict[str, Any] = Depends(require_session_admin_or_household_adult)):
    if user_id == admin["id"]:
        raise HTTPException(status_code=400, detail="Cannot delete your own active admin account")
    left_family = None
    with get_db() as db:
        if not admin.get("server_admin"):
            # Only the owner removes people, and only from their own household.
            if admin.get("household_role") != "owner":
                raise HTTPException(status_code=403, detail="Only the family owner can remove people")
            target = db.execute(
                "SELECT role FROM household_members WHERE household_id = ? AND user_id = ?",
                (admin["household_id"], user_id),
            ).fetchone()
            if not target:
                raise HTTPException(status_code=404, detail="User not found")
            if target["role"] == "owner":
                raise HTTPException(status_code=400, detail="Hand over ownership first")
            if target["role"] == "parent":
                # The account stays (it may belong to other households); it just leaves this one.
                db.execute(
                    "DELETE FROM household_members WHERE household_id = ? AND user_id = ?", (admin["household_id"], user_id)
                )
                left_family = admin["household_id"]
        elif db.execute("SELECT 1 FROM households WHERE owner_id = ?", (user_id,)).fetchone():
            raise HTTPException(status_code=400, detail="That account owns a family; change its owner first")
        if left_family is None:
            db.execute("DELETE FROM users WHERE id = ?", (user_id,))
    if left_family:
        # Tablets they set up for this family stop working, and so do their sign-ins tied to it.
        revoke_user_devices(user_id, left_family)
        end_household_sessions(user_id, left_family)
        return {"ok": True}
    # The account is gone: so are the home devices it set up, in every family.
    revoke_user_devices(user_id)
    delete_avatar(user_id)
    return {"ok": True}


@router.post("/api/admin/archives/upload")
async def admin_upload_archives(
    request: Request,
    files: list[UploadFile] = File(...),
    admin: dict[str, Any] = Depends(require_admin),
):
    ARCHIVES_DIR.mkdir(parents=True, exist_ok=True)
    ip = get_client_ip(request)
    results = []

    for upload in files:
        orig_name = Path(upload.filename or "").name
        if not orig_name.lower().endswith(".7z"):
            results.append({"filename": orig_name, "ok": False, "error": "Only .7z archives are supported"})
            continue

        tmp_path = ARCHIVES_DIR / f".upload_{uuid.uuid4().hex}.part"
        try:
            with tmp_path.open("wb") as out:
                while chunk := await upload.read(1024 * 1024):
                    out.write(chunk)
        except Exception as exc:
            tmp_path.unlink(missing_ok=True)
            results.append({"filename": orig_name, "ok": False, "error": str(exc)})
            continue
        results.append(await asyncio.to_thread(process_uploaded_archive, tmp_path, orig_name, admin, ip))

    return {"results": results}


@router.post("/api/admin/archives/upload-chunk")
async def admin_upload_chunk(
    request: Request,
    upload_id: str = Query(..., pattern=r"^[A-Za-z0-9_-]{8,64}$"),
    index: int = Query(..., ge=0),
    total: int = Query(..., ge=1, le=2000),
    filename: str = Query(...),
    size: int | None = Query(None, ge=0),
    admin: dict[str, Any] = Depends(require_admin),
):
    """Resumable upload for big files behind size-limited proxies.

    Send the raw bytes of each chunk as the request body (any content type).
    Re-sending an index is safe. If `size` (this chunk's byte length) is given and
    the bytes received differ, the chunk is rejected so the client can resend it.
    When every chunk 0..total-1 is present the
    archive is assembled and processed, and the result is returned.
    """
    orig_name = Path(filename).name
    if not orig_name.lower().endswith(".7z"):
        raise HTTPException(status_code=400, detail="Only .7z archives are supported")
    if index >= total:
        raise HTTPException(status_code=400, detail="index must be less than total")

    chunk_dir = ARCHIVES_DIR / ".chunks" / upload_id
    chunk_dir.mkdir(parents=True, exist_ok=True)
    part = chunk_dir / f"{index:05d}.chunk"
    tmp_part = chunk_dir / f"{index:05d}.tmp"
    with tmp_part.open("wb") as out:
        async for piece in request.stream():
            out.write(piece)
    if size is not None and tmp_part.stat().st_size != size:
        got = tmp_part.stat().st_size
        tmp_part.unlink(missing_ok=True)
        raise HTTPException(status_code=422, detail=f"Chunk {index} size mismatch: expected {size} bytes, got {got}")
    tmp_part.replace(part)

    have = {int(p.name[:5]) for p in chunk_dir.glob("*.chunk")}
    if len(have) < total or any(i not in have for i in range(total)):
        return {"done": False, "received": len(have), "total": total}

    ip = get_client_ip(request)
    assembled = ARCHIVES_DIR / f".upload_{uuid.uuid4().hex}.part"

    def assemble() -> None:
        with assembled.open("wb") as out:
            for i in range(total):
                with (chunk_dir / f"{i:05d}.chunk").open("rb") as src:
                    shutil.copyfileobj(src, out, 1024 * 1024)
        shutil.rmtree(chunk_dir, ignore_errors=True)

    await asyncio.to_thread(assemble)
    result = await asyncio.to_thread(process_uploaded_archive, assembled, orig_name, admin, ip)
    return {"done": True, "received": total, "total": total, "result": result}

