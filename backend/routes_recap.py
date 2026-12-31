from __future__ import annotations

import datetime as dt
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel

from . import recap
from .auth import require_user
from .db import get_db

router = APIRouter(tags=["recap"])


class PrefsBody(BaseModel):
    recapEnabled: bool | None = None
    supportHidden: bool | None = None


def _in_season(user: dict[str, Any], preview: bool) -> bool:
    return dt.date.today().month == 12 or (preview and user.get("role") == "admin")


def _status(user: dict[str, Any], preview: bool) -> dict[str, Any]:
    year = dt.date.today().year
    with get_db() as db:
        prefs = recap.get_prefs(db, user["id"])
        stats = recap.compute_stats(db, user["id"], year)
    in_season = _in_season(user, preview)
    available = recap.is_available(user["id"])
    # Apps that don't know `available` show the switch as off.
    enabled = available and prefs["recap_enabled"] != "0"
    dismissed = prefs["recap_dismissed_year"] == str(year)
    eligible = bool(stats["eligible"])
    return {
        "inSeason": in_season,
        "available": available,
        "enabled": enabled,
        "dismissed": dismissed,
        "eligible": eligible,
        "show": in_season and enabled and not dismissed and eligible,
        "year": year,
        "label": stats["label"],
    }


@router.get("/api/recap/status")
def recap_status(preview: bool = Query(False), user: dict[str, Any] = Depends(require_user)):
    return _status(user, preview)


@router.get("/api/recap")
def get_recap(preview: bool = Query(False), user: dict[str, Any] = Depends(require_user)):
    if not _in_season(user, preview):
        raise HTTPException(404, "Lantern Recap is available in December")
    with get_db() as db:
        wanted = recap.get_prefs(db, user["id"])["recap_enabled"] != "0"
    if not wanted or not recap.is_available(user["id"]):
        raise HTTPException(404, "Lantern Recap is turned off")
    out = recap.compute_recap(user["id"], dt.date.today().year)
    if not out.get("eligible"):
        raise HTTPException(404, "Not enough listening yet for a recap")
    return out


@router.post("/api/recap/dismiss")
def dismiss(user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        recap.set_pref(db, user["id"], "recap_dismissed_year", str(dt.date.today().year))
    return {"ok": True}


@router.post("/api/recap/restore")
def restore(user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        recap.set_pref(db, user["id"], "recap_dismissed_year", "")
    return {"ok": True}


def _prefs_out(user_id: str) -> dict[str, Any]:
    with get_db() as db:
        p = recap.get_prefs(db, user_id)
    return {
        "recapEnabled": p["recap_enabled"] != "0",
        "recapDismissedYear": p["recap_dismissed_year"] or None,
        "supportHidden": p["support_hidden"] == "1",
    }


@router.get("/api/me/prefs")
def get_prefs(user: dict[str, Any] = Depends(require_user)):
    return _prefs_out(user["id"])


@router.put("/api/me/prefs")
def put_prefs(body: PrefsBody, user: dict[str, Any] = Depends(require_user)):
    if body.recapEnabled is not None:
        if user.get("household_role") == "kid" and not user.get("parent_unlocked"):
            raise HTTPException(403, "A parent turns this on or off")
        with get_db() as db:
            recap.set_pref(db, user["id"], "recap_enabled", "1" if body.recapEnabled else "0")
    if body.supportHidden is not None:
        with get_db() as db:
            recap.set_pref(db, user["id"], "support_hidden", "1" if body.supportHidden else "")
    return _prefs_out(user["id"])
