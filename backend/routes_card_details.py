"""Server admin: see which categories and languages the library uses, and edit a card's details.

PUT /api/admin/cards/{slug}/tracks/order   JSON {order: [int], changedAt: number | null}
  Rearranges the tracks, library-wide. `order` is every displayed track number once, in the new order; `changedAt` is the
  card's `card.TracksChangedAt` as the app last saw it (null or 0: never changed). -> {card}, numbered 1..n again.
  For Audiobookshelf cards and cards made in Lantern. Errors: 404 unknown card, 422 not every track once, 409 another kind
  of card, the card changed since `changedAt`, or it is being refreshed or rearranged. The same order changes nothing.
  Afterwards a card with more than one audio file has new audio addresses, /api/audio/{slug}/{num}/{version}.
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel, ConfigDict, Field

from . import abs_cards, audio_prep, card_overrides, card_refresh, icon_store, image_gen
from .abs_source_client import AbsError
from .artwork import UploadError, compose_upload_art, needs_card_shape_fix, read_form_upload
from .archives import build_library, get_card_by_slug
from .auth import require_admin, require_user
from .card_overrides import apply_track_titles
from .chapters import chapterize
from .db import get_db, log_activity
from .parental import check_card
from .sources import SourceError

router = APIRouter(tags=["card-details"])


class CardDetails(BaseModel):
    """Send only the fields to change. "" clears the edit on an uploaded card; a null field is left alone."""

    title: str | None = Field(default=None, max_length=200)
    author: str | None = Field(default=None, max_length=200)
    description: str | None = Field(default=None, max_length=5000)
    category: str | None = Field(default=None, max_length=200)
    age: str | None = Field(default=None, max_length=200)
    language: str | None = Field(default=None, max_length=200)


def _unique_sorted(values: list[str]) -> list[str]:
    seen: dict[str, str] = {}
    for v in values:
        v = (v or "").strip()
        if v:
            seen.setdefault(v.casefold(), v)
    return sorted(seen.values(), key=str.casefold)


@router.get("/api/admin/card-facets")
def card_facets(_admin: dict[str, Any] = Depends(require_admin)):
    cards = build_library()
    return {
        "categories": _unique_sorted([(c.get("card") or {}).get("Category") or "" for c in cards]),
        "languages": _unique_sorted([(c.get("card") or {}).get("Languages") or "" for c in cards]),
    }


def shown_card(card: dict[str, Any] | None) -> dict[str, Any] | None:
    """The card as the apps show it: one track per chapter, renamed tracks with their first title. The edit form keeps
    working from the answer to each change, so an answer without the renames would make it forget them."""
    return apply_track_titles(chapterize(card)) if card else None


def apply_card_edits(slug: str, changes: dict[str, str], admin: dict[str, Any], client: str = "Web") -> dict[str, Any] | None:
    """Saves already-stripped detail changes for a card and returns the card. Raises HTTPException (404, 422)."""
    if "description" in changes and len(changes["description"]) > 5000:
        raise HTTPException(status_code=422, detail="Description is too long")
    with get_db() as db:
        is_abs = abs_cards.get_row(db, slug) is not None
        if not is_abs and get_card_by_slug(slug) is None:
            raise HTTPException(status_code=404, detail="Card not found")
        if "title" in changes and not changes["title"] and is_abs:
            raise HTTPException(status_code=422, detail="Title can't be empty")
        if is_abs:
            abs_cards.edit_abs_card(db, slug, changes)
        else:
            card_overrides.set_overrides(db, slug, changes)
    log_activity(
        "card_edit",
        user_id=admin["id"],
        username=admin["username"],
        card_slug=slug,
        client_name=client,
        details={"fields": sorted(changes)},
    )
    return get_card_by_slug(slug)


@router.patch("/api/admin/cards/{slug}")
def edit_card(slug: str, body: CardDetails, admin: dict[str, Any] = Depends(require_admin)):
    changes = {k: v.strip() for k, v in body.model_dump(exclude_none=True).items()}
    return {"card": shown_card(apply_card_edits(slug, changes, admin))}


def _log(event: str, admin: dict[str, Any], slug: str, client: str = "Web", **details: Any) -> None:
    log_activity(event, user_id=admin["id"], username=admin["username"], card_slug=slug, client_name=client, details=details)


@router.get("/api/card-art/{name}")
def card_art_file(name: str, user: dict[str, Any] = Depends(require_user)):
    path = card_overrides.art_path(name)
    if not path:
        raise HTTPException(status_code=404, detail="Picture not found")
    # Only for people who can see the card that owns this picture (shared to their household, shelf rules, approval).
    url = card_overrides.art_url(name)
    card = next((c for c in build_library() if c.get("coverUrl") == url), None)
    try:
        check_card(user, card, "Picture not found")
    except HTTPException:
        raise HTTPException(status_code=404, detail="Picture not found") from None
    # The file name changes with the picture, so it can be kept for good.
    return FileResponse(path, media_type="image/jpeg", headers={"Cache-Control": "private, max-age=31536000, immutable", "X-Content-Type-Options": "nosniff"})


@router.put("/api/admin/cards/{slug}/art")
async def set_card_art(slug: str, request: Request, admin: dict[str, Any] = Depends(require_admin)):
    """Uses an uploaded PNG, JPEG or WebP as the card's picture (cropped like Audiobookshelf covers). A refresh keeps it.
    Archive cards keep it as an override beside the archive."""
    if await run_in_threadpool(get_card_by_slug, slug) is None:
        raise HTTPException(status_code=404, detail="Card not found")
    try:
        raw = await read_form_upload(request)
        art = await run_in_threadpool(compose_upload_art, raw)
    except UploadError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    try:
        card = await run_in_threadpool(image_gen.save_card_art, slug, art, admin, "Web", None, bool(needs_card_shape_fix(raw)))
    except LookupError:
        raise HTTPException(status_code=404, detail="Card not found") from None
    return {"card": shown_card(card)}


async def reset_art_for(slug: str, admin: dict[str, Any], client: str = "Web") -> dict[str, Any] | None:
    """Back to the automatic picture: fetched from Audiobookshelf again, or the archive's own cover. Returns the card."""
    with get_db() as db:
        if abs_cards.get_row(db, slug) is not None:
            try:
                await abs_cards.reset_art(db, slug)
            except AbsError:
                raise HTTPException(status_code=502, detail="Couldn't reach the Audiobookshelf server") from None
        elif get_card_by_slug(slug) is None:
            raise HTTPException(status_code=404, detail="Card not found")
        else:
            card_overrides.clear_art(db, slug)
    _log("card_art_reset", admin, slug, client)
    return get_card_by_slug(slug)


@router.delete("/api/admin/cards/{slug}/art")
async def reset_card_art(slug: str, admin: dict[str, Any] = Depends(require_admin)):
    """Back to the automatic picture: fetched from Audiobookshelf again, or the archive's own cover."""
    return {"card": shown_card(await reset_art_for(slug, admin))}


def _card_exists(db, slug: str) -> None:
    if abs_cards.get_row(db, slug) is None and get_card_by_slug(slug) is None:
        raise HTTPException(status_code=404, detail="Card not found")


def _save_icon(db, slug: str, num: int, icon_id: str | None) -> None:
    """Sets (or with None clears) a track's icon, on either kind of card. Raises HTTPException (404)."""
    if abs_cards.get_row(db, slug) is not None:
        try:
            abs_cards.set_track_icon(db, slug, num, icon_id)
        except IndexError:
            raise HTTPException(status_code=404, detail="Track not found") from None
        return
    card = get_card_by_slug(slug)
    if card is None:
        raise HTTPException(status_code=404, detail="Card not found")
    if num not in {int(t.get("num") or 0) for t in card.get("tracks") or []}:
        raise HTTPException(status_code=404, detail="Track not found")
    card_overrides.set_track_icon(db, slug, num, icon_id)


def set_icon(slug: str, num: int, icon_id: str, admin: dict[str, Any], client: str = "Web") -> dict[str, Any] | None:
    """Gives a track of a card an icon from the library (checked by the caller). Returns the card."""
    with get_db() as db:
        _save_icon(db, slug, num, icon_id)
    _log("track_icon_set", admin, slug, client, track=num)
    return get_card_by_slug(slug)


@router.put("/api/admin/cards/{slug}/tracks/{num}/icon")
async def set_track_icon(slug: str, num: int, request: Request, admin: dict[str, Any] = Depends(require_admin)):
    """Sets a track's icon. Send JSON `{"iconId": "..."}` (an id from /api/admin/icons) or a multipart `file`
    (PNG, JPEG or WebP; scaled to 16x16 when bigger)."""
    with get_db() as db:
        _card_exists(db, slug)
    kind = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
    try:
        if kind == "multipart/form-data":
            icon_id = await run_in_threadpool(icon_store.save_uploaded_icon, await read_form_upload(request))
        else:
            try:
                body = await request.json()
            except ValueError:
                body = None
            icon_id = body.get("iconId") if isinstance(body, dict) else None
            if not isinstance(icon_id, str) or not icon_store.icon_path(icon_id):
                raise HTTPException(status_code=422, detail="Unknown icon")
    except UploadError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    return {"card": shown_card(set_icon(slug, num, icon_id, admin))}


@router.delete("/api/admin/cards/{slug}/tracks/{num}/icon")
def clear_track_icon(slug: str, num: int, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        _save_icon(db, slug, num, None)
    _log("track_icon_clear", admin, slug, track=num)
    return {"card": shown_card(get_card_by_slug(slug))}


MAX_TRACK_TITLE = 200


class TrackTitles(BaseModel):
    """Displayed track number -> new title. "" puts that track back to its own title."""

    titles: dict[str, str]


def set_titles(slug: str, titles: dict[int, str], admin: dict[str, Any], client: str = "Web") -> dict[str, Any] | None:
    """Renames tracks of any card by displayed track number (merged with earlier renames). Returns the card.
    Raises HTTPException (404 unknown card, 422 bad number or title)."""
    clean = {n: (t or "").strip() for n, t in titles.items()}
    if not clean:
        raise HTTPException(status_code=422, detail="Send at least one track title")
    if any(len(t) > MAX_TRACK_TITLE for t in clean.values()):
        raise HTTPException(status_code=422, detail=f"Track titles are at most {MAX_TRACK_TITLE} characters")
    card = get_card_by_slug(slug)
    if card is None:
        raise HTTPException(status_code=404, detail="Card not found")
    count = len(chapterize(card).get("tracks") or [])
    if any(not 1 <= n <= count for n in clean):
        raise HTTPException(status_code=422, detail=f"Track numbers go from 1 to {count}")
    with get_db() as db:
        card_overrides.set_track_titles(db, slug, clean)
    _log("track_titles_set", admin, slug, client, tracks=sorted(clean))
    return get_card_by_slug(slug)


@router.put("/api/admin/cards/{slug}/tracks/titles")
def set_track_titles(slug: str, body: TrackTitles, admin: dict[str, Any] = Depends(require_admin)):
    """Renames tracks. `{"titles": {"3": "New name", "5": ""}}`; the number is the displayed track number
    (one per chapter for a one-file book) and "" resets that track. The card is returned with chapters, like
    the web app shows it."""
    titles: dict[int, str] = {}
    for key, value in body.titles.items():
        if not key.strip().isdigit():
            raise HTTPException(status_code=422, detail="Track numbers must be whole numbers")
        titles[int(key)] = value
    card = set_titles(slug, titles, admin)
    return {"card": shown_card(card)}


NOT_REARRANGEABLE = "Duplicate this card first. Only cards made in Lantern and Audiobookshelf books can be rearranged."


class TrackOrder(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    order: list[int] = Field(max_length=2000)
    changed_at: float | None = Field(default=None, alias="changedAt")


@router.put("/api/admin/cards/{slug}/tracks/order")
def set_track_order(slug: str, body: TrackOrder, admin: dict[str, Any] = Depends(require_admin)):
    card = get_card_by_slug(slug)
    if card is None:
        raise HTTPException(status_code=404, detail="Card not found")
    from_abs = card.get("source") == "audiobookshelf"
    if not from_abs and not (card.get("card") or {}).get("CardID", "").startswith("lnt"):
        raise HTTPException(status_code=409, detail=NOT_REARRANGEABLE)
    count = len(chapterize(card).get("tracks") or [])
    if sorted(body.order) != list(range(1, count + 1)):
        raise HTTPException(status_code=422, detail="Send every track number once")
    if not card_refresh.start_reorder(slug):
        raise HTTPException(status_code=409, detail=card_refresh.BUSY)
    try:
        card = get_card_by_slug(slug)  # read again now that nothing else is rearranging it
        if card is None:
            raise HTTPException(status_code=404, detail="Card not found")
        changed = float((card.get("card") or {}).get("TracksChangedAt") or 0)
        if abs(changed - (body.changed_at or 0)) > 0.0005 or len(chapterize(card).get("tracks") or []) != count:
            raise HTTPException(status_code=409, detail=card_refresh.REORDER_CHANGED)
        if body.order == list(range(1, count + 1)):
            return {"card": shown_card(card)}
        try:
            if from_abs:
                with get_db() as db:
                    abs_cards.reorder_abs_card(db, slug, body.order)
            else:
                card_refresh.reorder(slug, card, body.order)
        except SourceError as exc:
            raise HTTPException(status_code=exc.status, detail=str(exc)) from None
        except (audio_prep.AudioPrepError, OSError, ValueError, KeyError):
            raise HTTPException(status_code=500, detail="The card could not be rearranged. Nothing was changed.") from None
    finally:
        card_refresh.end_reorder(slug)
    _log("tracks_reordered", admin, slug, tracks=count)
    return {"card": shown_card(get_card_by_slug(slug))}
