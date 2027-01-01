"""NFC card links: which book a family's physical card plays.

  GET    /api/nfc/links              an adult: every link with its book's title, and the switch; a child: only the links
                                     they may open, plus the bare IDs of cards linked to a book they may not
  PUT    /api/nfc/links/{cardId}     {slug, start?, loop?, originalTitle?}: link a card to a book and say how it plays:
                                     start is "resume" or "beginning", loop repeats the book. originalTitle is the
                                     name of the original card: left out or null it keeps the stored one, "" clears
                                     it, else it is cleaned and saved. Left out, an existing link keeps its
                                     value and a new link gets resume / no loop (adults of the family)
  PUT    /api/nfc/links/{cardId}/original-title
                                     {title}: store the original card's name only when the link has none yet, so an
                                     automatic lookup never replaces a name a parent typed. 404 when the family has no
                                     such link; a blank name changes nothing (adults of the family)
  DELETE /api/nfc/links/{cardId}     remove a link (adults of the family)
  PUT    /api/nfc/relink             {allow}: let parents relink cards whose own book is in the library (adults)

Only the card's ID (and its name, when known) is ever sent or stored: never the rest of the card's web address. An
adult's list gives each link an originalTitle (the stored name, else the title of the card's own book when the family
library has it, else null); a child's answer never has it. See nfc_links.py.
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel

from . import routes_library
from .auth import require_member, require_session_household_adult
from .db import get_db
from .nfc_links import (
    MAX_LINKS,
    MAX_RAW_ORIGINAL_TITLE,
    START_MODES,
    clean_card_id,
    clean_original_title,
    clear_original_title,
    count_links,
    effective_for_child,
    fill_original_title,
    get_allow_relink,
    has_link,
    link_options,
    list_links,
    own_book_slug,
    remove_link,
    save_link,
    set_allow_relink,
)
from .parental import CardFilter, check_card

router = APIRouter(tags=["nfc"])


class LinkBody(BaseModel):
    slug: str
    start: str | None = None
    loop: bool | None = None
    originalTitle: str | None = None


class OriginalTitleBody(BaseModel):
    title: str


class RelinkBody(BaseModel):
    allow: bool


def _family_cards(flt: CardFilter) -> list[dict[str, Any]]:
    """The whole family library (what its parents see), whatever a child's own shelf or lock allows."""
    return [c for c in routes_library.build_library() if flt.is_shared(c["slug"])]


def _is_child(user: dict[str, Any]) -> bool:
    return user.get("household_role") == "kid"


def _out(user: dict[str, Any]) -> dict[str, Any]:
    flt = CardFilter(user)
    cards = _family_cards(flt)
    with get_db() as db:
        allow = get_allow_relink(db, user["household_id"])
        links = list_links(db, user["household_id"])
    if _is_child(user):
        ok, blocked = effective_for_child(links, cards, flt.allows, allow)
        return {"adult": False, "links": ok, "blocked": blocked, "maxLinks": MAX_LINKS}
    by_slug = {c["slug"]: c for c in cards}
    out = []
    for link in links:
        card = by_slug.get(link["slug"])
        # The name a parent or lookup stored, else the title of the card's own book when the family has it.
        own = own_book_slug(cards, link["cardId"])
        own_title = ((by_slug[own].get("card") or {}).get("Title") or None) if own in by_slug else None
        out.append(
            {
                "cardId": link["cardId"],
                "slug": link["slug"] if card else None,
                "title": ((card.get("card") or {}).get("Title") or "") if card else None,
                "linkedAt": link["linkedAt"],
                "start": link["start"],
                "loop": link["loop"],
                "originalTitle": link["originalTitle"] or own_title,
            }
        )
    return {"adult": True, "allowRelink": allow, "links": out, "blocked": [], "maxLinks": MAX_LINKS}


@router.get("/api/nfc/links")
def get_links(user: dict[str, Any] = Depends(require_member)):
    return _out(user)


@router.put("/api/nfc/links/{card_id}")
def put_link(card_id: str, body: LinkBody, adult: dict[str, Any] = Depends(require_session_household_adult)):
    card_id = clean_card_id(card_id)
    if not card_id:
        raise HTTPException(status_code=400, detail="That card ID is not valid")
    if body.start is not None and body.start not in START_MODES:
        raise HTTPException(status_code=400, detail="start must be resume or beginning")
    if body.originalTitle is not None and len(body.originalTitle) > MAX_RAW_ORIGINAL_TITLE:
        raise HTTPException(status_code=400, detail="That card name is too long")
    if not body.slug or len(body.slug) > 200:
        raise HTTPException(status_code=404, detail="Book not found")
    check_card(adult, routes_library.get_card_by_slug(body.slug), "Book not found")
    household = adult["household_id"]
    with get_db() as db:
        # BEGIN IMMEDIATE so two saves at once can't both slip under the limit.
        db.execute("BEGIN IMMEDIATE")
        if not get_allow_relink(db, household) and own_book_slug(_family_cards(CardFilter(adult)), card_id):
            raise HTTPException(status_code=409, detail="That card's own book is in your library. Turn on relinking in Settings to change it.")
        old = link_options(db, household, card_id)
        if old is None and count_links(db, household) >= MAX_LINKS:
            raise HTTPException(status_code=409, detail=f"A family can link up to {MAX_LINKS} cards")
        # An older app sends neither option: keep what the link had, or the defaults for a new link.
        start, loop = old or ("resume", False)
        save_link(
            db, household, card_id, body.slug, adult["id"],
            start if body.start is None else body.start, loop if body.loop is None else body.loop,
            None if body.originalTitle is None else clean_original_title(body.originalTitle),
        )
        if body.originalTitle is not None and not clean_original_title(body.originalTitle):
            clear_original_title(db, household, card_id)
    return _out(adult)


@router.put("/api/nfc/links/{card_id}/original-title")
def put_original_title(card_id: str, body: OriginalTitleBody, adult: dict[str, Any] = Depends(require_session_household_adult)):
    if not clean_card_id(card_id):
        raise HTTPException(status_code=404, detail="Link not found")
    household = adult["household_id"]
    with get_db() as db:
        if not has_link(db, household, card_id):
            raise HTTPException(status_code=404, detail="Link not found")
        title = clean_original_title(body.title[:MAX_RAW_ORIGINAL_TITLE])
        if title:
            fill_original_title(db, household, card_id, title)
    return _out(adult)


@router.delete("/api/nfc/links/{card_id}")
def delete_link(card_id: str, adult: dict[str, Any] = Depends(require_session_household_adult)):
    if not clean_card_id(card_id):
        raise HTTPException(status_code=404, detail="Link not found")
    with get_db() as db:
        if not remove_link(db, adult["household_id"], card_id):
            raise HTTPException(status_code=404, detail="Link not found")
    return _out(adult)


@router.put("/api/nfc/relink")
def put_relink(body: RelinkBody, adult: dict[str, Any] = Depends(require_session_household_adult)):
    with get_db() as db:
        set_allow_relink(db, adult["household_id"], body.allow)
    return _out(adult)
