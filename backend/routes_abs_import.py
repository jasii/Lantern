"""Server admin: bulk import of Audiobookshelf books (suggestions for the review screen, and the background job).

The jobs routes also serve card jobs; a parent sees only their family's jobs."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator

from . import abs_import, abs_sources
from . import collection_store as store
from . import sharing
from .archives import build_library
from .auth import require_admin, require_card_adder
from .db import get_db, log_activity
from .routes_abs_cards import Overrides

router = APIRouter(tags=["abs-import"])


class SuggestIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    source_id: str = Field(alias="sourceId", max_length=100)
    item_ids: list[str] = Field(alias="itemIds", min_length=1, max_length=abs_import.MAX_ITEMS)


class CollectionPick(BaseModel):
    """An existing collection ({id}) or a new one ({newName})."""

    model_config = ConfigDict(populate_by_name=True)

    id: str | None = Field(default=None, max_length=100)
    new_name: str | None = Field(default=None, alias="newName", max_length=abs_import.MAX_NAME)

    @model_validator(mode="after")
    def _one(self) -> "CollectionPick":
        self.new_name = " ".join((self.new_name or "").split()) or None
        if bool(self.id) == bool(self.new_name):
            raise ValueError("Pick an existing collection or give a new name")
        return self

    def plain(self) -> dict[str, str]:
        return {"id": self.id} if self.id else {"newName": self.new_name or ""}


class JobItem(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    item_id: str = Field(alias="itemId", max_length=100)
    overrides: Overrides | None = None
    collection: CollectionPick | None = None


class JobIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    source_id: str = Field(alias="sourceId", max_length=100)
    items: list[JobItem] = Field(min_length=1, max_length=abs_import.MAX_ITEMS)
    batch_collection: CollectionPick | None = Field(default=None, alias="batchCollection")
    households: list[str] = Field(default_factory=lambda: ["all"], max_length=200)


def _log(event: str, admin: dict[str, Any], **details: Any) -> None:
    log_activity(event, user_id=admin["id"], username=admin["username"], client_name="Web", details=details)


@router.post("/api/admin/abs-import/suggest")
async def suggest(body: SuggestIn, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        try:
            return await abs_import.suggest(db, body.source_id, body.item_ids)
        except KeyError:
            raise HTTPException(status_code=404, detail="Server not found") from None


def _check_collections(db, picks: list[CollectionPick]) -> None:
    keys = {p.id for p in picks if p.id}
    if not keys:
        return
    found = {c["key"] for c in store.all_collections(db, build_library()) if not c["hidden"]}
    if keys - found:
        raise HTTPException(status_code=404, detail="Collection not found")


@router.post("/api/admin/abs-import/jobs", status_code=201)
async def start(body: JobIn, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        if not abs_sources.get(db, body.source_id):
            raise HTTPException(status_code=404, detail="Server not found")
        everyone = sharing.all_household_ids(db)
        if body.households == ["all"]:
            chosen = ["all"]
        else:
            unknown = [h for h in body.households if h not in everyone]
            if unknown or "all" in body.households:
                raise HTTPException(status_code=404, detail="Family not found")
            chosen = list(dict.fromkeys(body.households))
        picks = [i.collection for i in body.items if i.collection] + ([body.batch_collection] if body.batch_collection else [])
        _check_collections(db, picks)
        if abs_import.running_job(db):
            raise HTTPException(status_code=409, detail="An import is already running. Wait for it to finish or cancel it.")
        seen: set[str] = set()
        items = []
        for i in body.items:
            if i.item_id in seen:
                continue
            seen.add(i.item_id)
            items.append(
                {
                    "itemId": i.item_id,
                    "overrides": i.overrides.model_dump(exclude_none=True) if i.overrides else {},
                    "collection": i.collection.plain() if i.collection else None,
                }
            )
        job_id = abs_import.create_job(
            db, body.source_id, items, body.batch_collection.plain() if body.batch_collection else None, chosen, admin["id"]
        )
        db.commit()
        row = abs_import.get_job(db, job_id)
        out = abs_import.job_view(row, True)
    abs_import.start_job(job_id)
    _log("abs_import_start", admin, job=job_id, books=len(items))
    return out


def _own_job(db, job_id: str, user: dict[str, Any]):
    """The job, for the server admin; a parent gets only their family's card jobs."""
    row = abs_import.get_job(db, job_id)
    if row and not user.get("server_admin"):
        if row["household_id"] != user["household_id"] or row["kind"] not in ("create", "original", "duplicate"):
            row = None
    if not row:
        raise HTTPException(status_code=404, detail="Import not found")
    return row


@router.get("/api/admin/abs-import/jobs")
def jobs(user: dict[str, Any] = Depends(require_card_adder)):
    with get_db() as db:
        return {"jobs": abs_import.recent_jobs(db, None if user.get("server_admin") else user["household_id"])}


@router.get("/api/admin/abs-import/jobs/{job_id}")
def job(job_id: str, user: dict[str, Any] = Depends(require_card_adder)):
    with get_db() as db:
        return abs_import.job_view(_own_job(db, job_id, user), True)


@router.post("/api/admin/abs-import/jobs/{job_id}/cancel")
def cancel(job_id: str, user: dict[str, Any] = Depends(require_card_adder)):
    with get_db() as db:
        _own_job(db, job_id, user)
        stopped = abs_import.cancel_job(db, job_id)
        db.commit()
        out = abs_import.job_view(abs_import.get_job(db, job_id), True)
    if stopped:
        _log("abs_import_cancel", user, job=job_id)
    return out
