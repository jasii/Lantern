"""Track pictures for making a card: the library icons, matching them to track names, and drawing a new one.

For card adders (require_card_adder). Anyone but the server admin only gets icons, and titles, from cards they can see in
the library (parental.CardFilter). The bundled number icons are not listed or matched here.

GET  /api/admin/cards/icons?q=&page=&page_size=  -> {items: [{id, url, titles, count}], total, canDraw: bool}
                                                    (canDraw: the server admin with picture making set up)
POST /api/admin/cards/icons/match                JSON {titles: [str, ... up to 500]}
                                                 -> {icons: [{id, url} | null, ...]} in the order of the titles
POST /api/admin/cards/icons/draw                 server admin only. JSON {title} -> {id, url}. Errors: {detail} with
                                                 image_gen's status (400 not set up, 429 busy or limit, 502 service)

A chosen icon goes into the make request as `iconId`, and `autoIcons` matches the rest: see routes_cards_create.py.
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel, Field

from . import icon_store, image_gen
from .archives import build_library
from .auth import require_admin, require_card_adder
from .cards_create import MAX_CARD_TRACKS
from .db import get_db
from .parental import CardFilter

router = APIRouter(tags=["card-icons"])


class MatchIn(BaseModel):
    titles: list[str] = Field(max_length=MAX_CARD_TRACKS)


class DrawIn(BaseModel):
    title: str = Field(max_length=200)


def _library(user: dict[str, Any]) -> tuple[list[dict[str, Any]], set[str] | None]:
    """The whole library, and the slugs this person's icons may come from (None: all)."""
    cards = build_library()
    if user.get("server_admin"):
        return cards, None
    return cards, {c["slug"] for c in CardFilter(user).apply(cards)}


def match_titles(
    user: dict[str, Any], titles: list[str], pieces: list[bool] | None = None, chosen: set[str] | None = None
) -> list[str | None]:
    """An icon id or None for each title, from the cards this person can see. Titles marked in `pieces` (of a split
    track) are matched after the others and around their pictures and the `chosen` ones, so whole tracks get what the
    card page showed."""
    cards, slugs = _library(user)
    pieces = pieces or [False] * len(titles)
    out: list[str | None] = [None] * len(titles)
    used = set(chosen or ())
    with get_db() as db:
        icon_store.ensure_library(db, cards)
        for piece in (False, True):
            places = [i for i, is_piece in enumerate(pieces) if is_piece is piece]
            for i, icon in zip(places, icon_store.match(db, [titles[i][:500] for i in places], slugs, used)):
                out[i] = icon
                if icon:
                    used.add(icon)
    return out


@router.get("/api/admin/cards/icons")
def card_icons(
    q: str = Query(default="", max_length=200),
    page: int = Query(default=1, ge=1),
    page_size: int = Query(default=60, ge=1, le=200),
    user: dict[str, Any] = Depends(require_card_adder),
):
    cards, slugs = _library(user)
    with get_db() as db:
        icon_store.ensure_library(db, cards)
        found = icon_store.search(db, q, page, page_size, slugs, numbers=False)
    return {**found, "canDraw": bool(user.get("server_admin")) and image_gen.is_ready()}


@router.post("/api/admin/cards/icons/match")
def match_icons(body: MatchIn, user: dict[str, Any] = Depends(require_card_adder)):
    found = match_titles(user, body.titles)
    return {"icons": [{"id": i, "url": icon_store.icon_url(i)} if i else None for i in found]}


@router.post("/api/admin/cards/icons/draw")
def draw_icon(body: DrawIn, _admin: dict[str, Any] = Depends(require_admin)):
    title = " ".join(body.title.split())
    if not title:
        raise HTTPException(status_code=400, detail="Give the track a name first")
    try:
        icon_id = image_gen.generate_icon(title)
    except image_gen.ImageGenError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    return {"id": icon_id, "url": icon_store.icon_url(icon_id)}
