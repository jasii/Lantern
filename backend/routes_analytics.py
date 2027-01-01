"""Admin listening analytics: overview, people and history."""
from __future__ import annotations

import time
from collections import defaultdict
from datetime import date, datetime, timedelta
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query

from .archives import remembered_library
from .avatar_photos import avatar_url
from .sharing import visible_slugs
from .auth import require_admin_or_household_adult
from .db import get_db
from .households import family_names, member_ids
from .digest import week_start, weekly_digest

router = APIRouter(tags=["admin-analytics"])

FINISHED_AT = 0.85
STARTED_AT = 0.20


def _client_label(raw: str, imported: bool = False) -> str:
    name = (raw or "").split("/")[0].strip()
    if not name:
        return "Unknown"
    # The old stream log wrote "Web" for anything that did not name itself, the Android app included.
    if name == "Web" and imported:
        return "Not recorded"
    if name in ("Web", "Mozilla"):
        return "Web browser"
    return name.split(" ")[0] if name.startswith("Lissen") else name


def _with_photo(user: dict[str, Any]) -> dict[str, Any]:
    return {**user, "avatarUrl": avatar_url(user["id"])}


def _midnight(day: date) -> float:
    return datetime(day.year, day.month, day.day).timestamp()


def _scope(viewer: dict[str, Any], scope: str | None = None) -> set[str] | None:
    """Whose listening this viewer may see: None for everyone (the server admin), else themselves and the household's children.

    Other adults of the household are left out, so a parent never sees a co-parent's listening.
    The server admin can ask for `scope=household` to get the same limited view of their active household.
    """
    if viewer.get("server_admin") and scope != "household":
        return None
    if not viewer.get("household_id"):
        return set()
    with get_db() as db:
        return member_ids(db, viewer["household_id"], roles=("kid",)) | {viewer["id"]}


def _load_plays(user_id: str | None = None, only: set[str] | None = None, household_id: str | None = None) -> list[dict[str, Any]]:
    """Every play, oldest first, with the card details and share of the card heard.

    `only` limits it to those people (a household's members); None means everyone. With a household
    given, plays of cards that household has not been given are left out.
    """
    cards = {c["slug"]: c for c in remembered_library()}
    wanted = only if user_id is None else {user_id} if only is None else only & {user_id}
    where, params = "", ()
    if wanted is not None:
        where, params = f"WHERE p.user_id IN ({','.join('?' * len(wanted))})", tuple(wanted)
    with get_db() as db:
        rows = db.execute(
            f"""
            SELECT p.*, u.username FROM play_sessions p JOIN users u ON u.id = p.user_id
            {where} ORDER BY p.started_at
            """,
            params,
        ).fetchall()
    if household_id:
        with get_db() as db:
            visible = visible_slugs(db, household_id, lambda: list(cards.values()))
        rows = [r for r in rows if r["card_slug"] not in cards or r["card_slug"] in visible]

    plays = []
    for r in rows:
        card = cards.get(r["card_slug"])
        total = sum(float(t.get("duration") or 0) for t in card["tracks"]) if card else 0.0
        progress = min(1.0, r["listen_sec"] / total) if total > 0 else None
        plays.append(
            {
                "id": r["id"],
                "userId": r["user_id"],
                "username": r["username"],
                "slug": r["card_slug"],
                "title": (card["card"].get("Title") if card else None) or r["card_title"] or r["card_slug"],
                "coverUrl": card.get("coverUrl") if card else None,
                "inLibrary": card is not None,
                "category": ((card["card"].get("Category") if card else None) or "other").strip().lower(),
                "client": _client_label(r["client_name"], r["session_key"] == "import"),
                "device": r["device_name"],
                "ip": r["ip_address"],
                "startedAt": r["started_at"],
                "lastAt": r["last_at"],
                "listenSec": r["listen_sec"],
                "estimated": bool(r["estimated"]),
                "progress": progress,
                "status": None
                if progress is None
                else "finished" if progress >= FINISHED_AT else "partial" if progress >= STARTED_AT else "sampled",
            }
        )
    return plays


def _window(days: int, plays: list[dict[str, Any]]) -> tuple[date, date]:
    today = date.today()
    if days > 0:
        return today - timedelta(days=days - 1), today
    first = date.fromtimestamp(plays[0]["startedAt"]) if plays else today
    return min(first, today - timedelta(days=6)), today


def _buckets(start: date, end: date) -> tuple[list[date], int]:
    span = (end - start).days + 1
    step = 1 if span <= 62 else 7 if span <= 400 else 30
    return [start + timedelta(days=i) for i in range(0, span, step)], step


def _summary(plays: list[dict[str, Any]]) -> dict[str, Any]:
    rated = [p for p in plays if p["status"]]
    finished = sum(p["status"] == "finished" for p in rated)
    return {
        "plays": len(plays),
        "listenSec": sum(p["listenSec"] for p in plays),
        "cards": len({p["slug"] for p in plays}),
        "people": len({p["userId"] for p in plays}),
        "finishedPct": round(100 * finished / len(rated)) if rated else None,
        "daysActive": len({date.fromtimestamp(p["startedAt"]) for p in plays}),
    }


def _ranked(plays: list[dict[str, Any]], key: str, limit: int) -> list[dict[str, Any]]:
    groups: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for p in plays:
        groups[p[key]].append(p)
    out = [
        {
            "key": k,
            "title": g[-1]["title"],
            "coverUrl": g[-1]["coverUrl"],
            "inLibrary": g[-1]["inLibrary"],
            "plays": len(g),
            "listenSec": sum(p["listenSec"] for p in g),
        }
        for k, g in groups.items()
    ]
    return sorted(out, key=lambda x: (-x["listenSec"], -x["plays"]))[:limit]


@router.get("/api/admin/analytics")
def admin_analytics(
    days: int = Query(default=30, ge=0, le=3660),
    user_id: str | None = Query(default=None),
    scope: str | None = Query(default=None),
    admin: dict[str, Any] = Depends(require_admin_or_household_adult),
):
    """`days=0` means all time. `user_id` limits everything to one person.

    A parent or owner sees themselves and their household's children; the server admin sees everyone (or `scope=household`).
    """
    only = _scope(admin, scope)
    with get_db() as db:
        users = [
            _with_photo(dict(r))
            for r in db.execute(
                "SELECT id, username, role, is_active, created_at, avatar, color FROM users ORDER BY created_at"
            ).fetchall()
        ]
    if only is not None:
        users = [u for u in users if u["id"] in only]
    if admin.get("server_admin"):
        # Server admin only: the same name can belong to people in different families.
        with get_db() as db:
            families = family_names(db)
        for u in users:
            u["families"] = families.get(u["id"], [])
    if user_id and not any(u["id"] == user_id for u in users):
        raise HTTPException(status_code=404, detail="User not found")

    everything = _load_plays(user_id, only, admin.get("household_id") if only is not None else None)
    start, end = _window(days, everything)
    start_ts = _midnight(start)
    plays = [p for p in everything if p["startedAt"] >= start_ts]

    prior = None
    if days > 0:
        prior_ts = _midnight(start - timedelta(days=days))
        prior = _summary([p for p in everything if prior_ts <= p["startedAt"] < start_ts])

    starts, step = _buckets(start, end)

    def series(subset: list[dict[str, Any]]) -> list[dict[str, Any]]:
        points = [{"date": d.isoformat(), "plays": 0, "listenSec": 0.0} for d in starts]
        for p in subset:
            i = (date.fromtimestamp(p["startedAt"]) - start).days // step
            if 0 <= i < len(points):
                points[i]["plays"] += 1
                points[i]["listenSec"] += p["listenSec"]
        return points

    weekday = [{"plays": 0, "listenSec": 0.0} for _ in range(7)]  # Sunday first
    hour = [{"plays": 0, "listenSec": 0.0} for _ in range(24)]
    for p in plays:
        t = datetime.fromtimestamp(p["startedAt"])
        for slot in (weekday[(t.weekday() + 1) % 7], hour[t.hour]):
            slot["plays"] += 1
            slot["listenSec"] += p["listenSec"]

    people = []
    if not user_id:
        for u in users:
            mine = [p for p in plays if p["userId"] == u["id"]]
            ever = [p["lastAt"] for p in everything if p["userId"] == u["id"]]
            people.append(
                {
                    "id": u["id"],
                    "username": u["username"],
                    "avatar": u["avatar"],
                    "color": u["color"],
                    "avatarUrl": u["avatarUrl"],
                    "role": u["role"],
                    "isActive": bool(u["is_active"]),
                    **({"families": u["families"]} if "families" in u else {}),
                    **_summary(mine),
                    "trend": [pt["listenSec"] for pt in series(mine)],
                    "lastAt": max(ever) if ever else None,
                }
            )
        people.sort(key=lambda x: (-x["listenSec"], x["username"].lower()))

    return {
        "days": days,
        "rangeDays": (end - start).days + 1,
        "bucketDays": step,
        "user": next((u for u in users if u["id"] == user_id), None),
        "totalPeople": len(users),
        "summary": _summary(plays),
        "prior": prior,
        "series": series(plays),
        "byWeekday": weekday,
        "byHour": hour,
        "status": {s: sum(p["status"] == s for p in plays) for s in ("finished", "partial", "sampled")},
        "topCards": _ranked(plays, "slug", 8),
        "categories": _ranked(plays, "category", 6),
        "clients": _ranked(plays, "client", 6),
        "people": people,
        "generatedAt": time.time(),
    }


@router.get("/api/admin/digest")
def admin_digest(scope: str | None = Query(default=None), admin: dict[str, Any] = Depends(require_admin_or_household_adult)):
    """Last 7 days per kid: top cards, time, new favourites and usual listening hour (server local time).

    A parent or owner gets their household's children only; the server admin gets every kid (or `scope=household`).
    """
    only = _scope(admin, scope)
    with get_db() as db:
        if only is None:
            sql, args = "SELECT id, username, avatar, color FROM users WHERE role = 'kid' AND is_active = 1 ORDER BY username COLLATE NOCASE", ()
        else:
            sql, args = (
                """
                SELECT u.id, u.username, u.avatar, u.color FROM users u
                JOIN household_members m ON m.user_id = u.id AND m.household_id = ? AND m.role = 'kid'
                WHERE u.is_active = 1 ORDER BY u.username COLLATE NOCASE
                """,
                (admin.get("household_id"),),
            )
        kids = [_with_photo(dict(r)) for r in db.execute(sql, args).fetchall()]
        families = family_names(db) if admin.get("server_admin") else None
    today = date.today()
    digest = weekly_digest(kids, _load_plays(None, only, admin.get("household_id") if only is not None else None), today)
    if families is not None:
        # Server admin only: the same name can belong to children in different families.
        digest = [{**k, "families": families.get(k["id"], [])} for k in digest]
    return {
        "since": week_start(today),
        "kids": digest,
        "generatedAt": time.time(),
    }


@router.get("/api/admin/history")
def admin_history(
    days: int = Query(default=30, ge=0, le=3660),
    user_id: str | None = Query(default=None),
    q: str = Query(default="", max_length=100),
    page: int = Query(default=1, ge=1),
    page_size: int = Query(default=20, ge=1, le=100),
    scope: str | None = Query(default=None),
    admin: dict[str, Any] = Depends(require_admin_or_household_adult),
):
    plays = _load_plays(user_id, only := _scope(admin, scope), admin.get("household_id") if only is not None else None)
    start, _ = _window(days, plays)
    start_ts = _midnight(start)
    needle = q.strip().lower()
    found = [
        p
        for p in reversed(plays)
        if p["startedAt"] >= start_ts
        and (not needle or any(needle in (p[k] or "").lower() for k in ("title", "username", "client", "device", "ip")))
    ]
    pages = max(1, -(-len(found) // page_size))
    page = min(page, pages)
    shown = found[(page - 1) * page_size : page * page_size]
    if admin.get("server_admin"):
        # Server admin only: the same name can belong to people in different families.
        with get_db() as db:
            families = family_names(db)
        shown = [{**p, "families": families.get(p["userId"], [])} for p in shown]
    return {
        "total": len(found),
        "page": page,
        "pages": pages,
        "plays": shown,
    }
