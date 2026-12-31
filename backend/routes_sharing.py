"""Server admin: which cards and collections each household has been given."""
from __future__ import annotations

from typing import Any, Literal

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field

from . import collection_store as store
from . import sharing
from .archives import build_library
from .auth import require_admin
from .db import get_db, log_activity

router = APIRouter(tags=["sharing"])

ALL = "all"


class HouseholdSharing(BaseModel):
    """Any field left out stays as it is; a list replaces what was shared."""

    model_config = ConfigDict(populate_by_name=True)

    auto_new_cards: bool | None = Field(default=None, alias="autoNewCards")
    collections: list[str] | None = None
    cards: list[str] | None = None
    add_cards: Literal["off", "ask", "auto"] | None = Field(default=None, alias="addCards")


class ShareRequest(BaseModel):
    households: list[str]  # household ids, or ["all"]
    collections: list[str] = []
    cards: list[str] = []


def _check(db, cards: list[dict[str, Any]], collections: list[str], slugs: list[str]) -> tuple[list[str], list[str]]:
    known = {c["slug"] for c in cards}
    unknown = [s for s in slugs if s not in known]
    if unknown:
        raise HTTPException(status_code=400, detail=f"Unknown book: {unknown[0]}")
    keys = list(dict.fromkeys(collections))
    if keys:
        existing = {c["key"] for c in store.all_collections(db, cards)}
        if any(key not in existing for key in keys):
            raise HTTPException(status_code=404, detail="Collection not found")
    return keys, list(dict.fromkeys(slugs))


def _targets(db, ids: list[str]) -> list[str]:
    everyone = sharing.all_household_ids(db)
    if ids == [ALL]:
        return everyone
    unknown = [i for i in ids if i not in everyone]
    if unknown:
        raise HTTPException(status_code=404, detail="Family not found")
    return list(dict.fromkeys(ids))


def _row(db, household: Any, cards: list[dict[str, Any]]) -> dict[str, Any]:
    hid = household["id"]
    return {
        "id": hid,
        "name": household["name"],
        "autoNewCards": bool(household["auto_new_cards"]),
        "addCards": household["add_cards"],
        "collections": sharing.shared_collection_keys(db, hid),
        "cards": sharing.shared_card_slugs(db, hid),
        "visibleCount": len(sharing.household_cards(db, hid, cards)),
    }


def _all_rows(db, cards: list[dict[str, Any]]) -> list[dict[str, Any]]:
    rows = db.execute("SELECT id, name, auto_new_cards, add_cards FROM households ORDER BY created_at, rowid").fetchall()
    return [_row(db, h, cards) for h in rows]


def _log(event: str, admin: dict[str, Any], **details: Any) -> None:
    log_activity(event, user_id=admin["id"], username=admin["username"], client_name="Web", details=details)


@router.get("/api/admin/sharing")
def list_sharing(admin: dict[str, Any] = Depends(require_admin)):
    cards = build_library()
    with get_db() as db:
        return {"households": _all_rows(db, cards)}


@router.get("/api/admin/households/{household_id}/sharing")
def household_sharing(household_id: str, admin: dict[str, Any] = Depends(require_admin)):
    """One family's shares and everything it could be given, in one small answer for the page that shares cards with it."""
    cards = build_library()
    with get_db() as db:
        household = db.execute("SELECT id, name, auto_new_cards, add_cards FROM households WHERE id = ?", (household_id,)).fetchone()
        if not household:
            raise HTTPException(status_code=404, detail="Family not found")
        row = _row(db, household, cards)
        collections = store.all_collections(db, cards)
    library = []
    for c in cards:
        meta = c.get("card") or {}
        library.append({
            "slug": c["slug"],
            "title": meta.get("Title") or c["slug"],
            "author": meta.get("Author") or "",
            "thumb": c.get("thumbUrl") or c.get("coverUrl"),
        })
    return {
        **row,
        "choices": {
            "collections": [{"key": c["key"], "name": c["name"], "count": len(c["slugs"])} for c in collections if not c["hidden"]],
            "library": library,
        },
    }


@router.put("/api/admin/households/{household_id}/sharing")
def put_household_sharing(household_id: str, body: HouseholdSharing, admin: dict[str, Any] = Depends(require_admin)):
    cards = build_library()
    with get_db() as db:
        household = db.execute("SELECT id, name, auto_new_cards, add_cards FROM households WHERE id = ?", (household_id,)).fetchone()
        if not household:
            raise HTTPException(status_code=404, detail="Family not found")
        keys, slugs = _check(db, cards, body.collections or [], body.cards or [])
        if body.auto_new_cards is not None:
            db.execute("UPDATE households SET auto_new_cards = ? WHERE id = ?", (1 if body.auto_new_cards else 0, household_id))
        if body.add_cards is not None:
            db.execute("UPDATE households SET add_cards = ? WHERE id = ?", (body.add_cards, household_id))
        if body.collections is not None:
            db.execute("DELETE FROM household_collection_shares WHERE household_id = ?", (household_id,))
            sharing.share_collections(db, [household_id], keys)
        if body.cards is not None:
            db.execute("DELETE FROM household_card_shares WHERE household_id = ?", (household_id,))
            sharing.share_cards(db, [household_id], slugs)
        household = db.execute("SELECT id, name, auto_new_cards, add_cards FROM households WHERE id = ?", (household_id,)).fetchone()
        out = _row(db, household, cards)
    _log("sharing_update", admin, household=household_id)
    return out


def _apply(body: ShareRequest, admin: dict[str, Any], add: bool) -> dict[str, Any]:
    cards = build_library()
    with get_db() as db:
        ids = _targets(db, body.households)
        keys, slugs = _check(db, cards, body.collections, body.cards)
        if add:
            sharing.share_collections(db, ids, keys)
            sharing.share_cards(db, ids, slugs)
        else:
            sharing.unshare_collections(db, ids, keys)
            sharing.unshare_cards(db, ids, slugs)
        rows = [r for r in _all_rows(db, cards) if r["id"] in ids]
    _log("share_cards" if add else "unshare_cards", admin, households=len(ids), collections=len(keys), cards=len(slugs))
    return {"households": rows}


@router.post("/api/admin/sharing/share")
def share(body: ShareRequest, admin: dict[str, Any] = Depends(require_admin)):
    return _apply(body, admin, True)


@router.post("/api/admin/sharing/unshare")
def unshare(body: ShareRequest, admin: dict[str, Any] = Depends(require_admin)):
    """Takes a single-card or collection share away. A card stays visible while another share still covers it."""
    return _apply(body, admin, False)
