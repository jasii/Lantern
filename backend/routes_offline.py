"""Offline downloads for a device: what it may keep (manifest) and syncing the listening done without a connection."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field

from .archives import build_library
from . import loudness
from .auth import require_user
from .chapters import wants_chapters
from .db import get_db
from .offline import MAX_EVENTS, allowed_cards, build_manifest, manifest_card, save_device_books, sync_events

router = APIRouter(prefix="/api/offline", tags=["offline"])


class OfflineEvent(BaseModel):
    id: str
    slug: str
    track: int
    position: float = 0
    seconds: float = 0
    started_at: float = Field(alias="startedAt")
    ended_at: float = Field(alias="endedAt")
    model_config = ConfigDict(populate_by_name=True)


class SyncRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    device_id: str = Field(default="", alias="deviceId")
    events: list[OfflineEvent]
    include_manifest: bool = Field(default=False, alias="includeManifest")


class SavedRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    device_id: str = Field(default="", alias="deviceId")
    slugs: list[str]


@router.put("/saved")
def saved(body: SavedRequest, user: dict[str, Any] = Depends(require_user)):
    """Every book this person has saved on this device. It only ever speaks for the person signed in."""
    if not body.device_id:
        raise HTTPException(status_code=400, detail="A device ID is needed")
    known = {c["slug"] for c in build_library()} if body.slugs else set()
    with get_db() as db:
        save_device_books(db, user["id"], body.device_id, [s for s in body.slugs if s in known])
    return {"ok": True}


@router.get("/manifest")
def manifest(request: Request, user: dict[str, Any] = Depends(require_user)):
    return build_manifest(user, build_library(), wants_chapters(request))


@router.get("/cards/{slug}")
def offline_card(slug: str, request: Request, user: dict[str, Any] = Depends(require_user)):
    for card in allowed_cards(user, build_library()):
        if card["slug"] == slug:
            with get_db() as db:
                gain = loudness.gains(db, [card])[slug]
            return manifest_card(card, wants_chapters(request), gain)
    raise HTTPException(status_code=404, detail="Card not found")


@router.post("/sync")
def sync(body: SyncRequest, request: Request, user: dict[str, Any] = Depends(require_user)):
    if len(body.events) > MAX_EVENTS:
        raise HTTPException(status_code=400, detail=f"Send at most {MAX_EVENTS} events at a time")
    library = build_library()
    chapters = wants_chapters(request)
    result = sync_events(user, body.device_id, [e.model_dump(by_alias=True) for e in body.events], library, chapters)
    if body.include_manifest:
        result["manifest"] = build_manifest(user, library, chapters)
    return result
