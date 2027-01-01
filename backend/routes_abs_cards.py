"""Server admin: turn Audiobookshelf books into cards, refresh them, remove them.

Audio is never copied. See abs_cards.py for how cards are stored and played.
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel, ConfigDict, Field

from . import abs_cards, abs_sources
from .abs_source_client import AbsError
from .auth import require_admin
from .db import get_db, log_activity

router = APIRouter(tags=["abs-cards"])


class Overrides(BaseModel):
    title: str | None = Field(default=None, max_length=300)
    author: str | None = Field(default=None, max_length=300)
    description: str | None = Field(default=None, max_length=5000)
    category: str | None = Field(default=None, max_length=100)
    age: str | None = Field(default=None, max_length=50)
    language: str | None = Field(default=None, max_length=50)


class CreateCard(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    source_id: str = Field(alias="sourceId", max_length=100)
    item_id: str = Field(alias="itemId", max_length=100)
    overrides: Overrides | None = None


def _log(event: str, admin: dict[str, Any], slug: str, **details: Any) -> None:
    log_activity(event, user_id=admin["id"], username=admin["username"], card_slug=slug, client_name="Web", details=details)


def _summary(db: Any, slug: str) -> dict[str, Any]:
    card = abs_cards.card_dict(abs_cards.get_row(db, slug))
    return {
        "slug": slug,
        "cardId": card["card"]["CardID"],
        "title": card["card"]["Title"],
        "tracks": len(card["tracks"]),
        "duration": sum(t["duration"] for t in card["tracks"]),
        "coverUrl": card["coverUrl"],
    }


@router.post("/api/admin/abs-cards", status_code=201)
async def create_card(body: CreateCard, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        if not abs_sources.get(db, body.source_id):
            raise HTTPException(status_code=404, detail="Server not found")
        try:
            slug = await abs_cards.create_abs_card(
                db, body.source_id, body.item_id, body.overrides.model_dump(exclude_none=True) if body.overrides else None
            )
        except abs_cards.CardExists as exists:
            raise HTTPException(status_code=409, detail={"message": "That book is already a card", "slug": exists.slug}) from None
        except AbsError as err:
            raise HTTPException(status_code=502, detail=str(err)) from None
        out = _summary(db, slug)
    _log("abs_card_create", admin, slug, source=body.source_id)
    return out


@router.get("/api/admin/abs-cards/preview-tracks")
async def preview_tracks(
    source: str = Query(max_length=100), item: str = Query(max_length=100), title: str | None = Query(default=None, max_length=300),
    admin: dict[str, Any] = Depends(require_admin),
):
    """The tracks a card made from this book would have, before it exists. The numbers are the ones the track
    title and icon routes use once the card is made."""
    with get_db() as db:
        found = abs_sources.get(db, source)
    if not found:
        raise HTTPException(status_code=404, detail="Server not found")
    try:
        book = await abs_cards.remote.get_item(found["base_url"], found["api_key"], item)
        tracks = abs_cards.preview_tracks(book, (title or "").strip() or None)
    except AbsError as err:
        raise HTTPException(status_code=502, detail=str(err)) from None
    return {"tracks": tracks}


@router.post("/api/admin/abs-cards/{slug}/refresh")
async def refresh_card(slug: str, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        try:
            await abs_cards.refresh_abs_card(db, slug)
        except KeyError:
            raise HTTPException(status_code=404, detail="Card not found") from None
        except AbsError as err:
            raise HTTPException(status_code=502, detail=str(err)) from None
        out = _summary(db, slug)
    _log("abs_card_refresh", admin, slug)
    return out


@router.delete("/api/admin/abs-cards/{slug}")
def delete_card(slug: str, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        if not abs_cards.delete_abs_card(db, slug):
            raise HTTPException(status_code=404, detail="Card not found")
    _log("abs_card_delete", admin, slug)
    return {"ok": True}
