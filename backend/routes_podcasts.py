"""Server admin: find podcasts, import episodes into a card draft, and refresh a card made from them.

All routes need the server admin (403 for anyone else). JSON uses camelCase. Downloads follow podcasts.py: https only, public
addresses only. A feed address can hold a private token, so it is never logged or echoed in an error or a job.

GET  /api/admin/podcasts/search?q=...      -> {results: [{id, feedUrl, title, author, coverUrl, episodeCount, language}]}
  Apple's public search, kept 5 minutes. Results without a usable feed address are left out; language is "" when Apple gives
  none. Errors as /api/admin/sources/search: 400 empty q; 502 {detail, error, results: [], page: 1, hasMore: false}.
POST /api/admin/podcasts/feed      {url}   -> {title, author, description, language, coverUrl, episodes: [Episode], more}
  Episode = {id, title, date (epoch seconds or null), duration (seconds or null), size (bytes or null), description (300
  characters at most)}, newest first, 500 at most (`more` when cut). Kept 5 minutes.
  400 bad address, 404 no episodes, 422 "That isn't a podcast feed", 502 the source is down.
POST /api/admin/podcasts/import    {url, episodes: [id, 1..50]} -> 201 {jobId}; 409 while any source import runs.
  The job is a source import (see routes_sources.py) with source_id "podcast": tracks are newest episode first, the track title
  is the episode title, prefill is the podcast's. Failed files and retry work as for the other sources.
  The draft view then has podcast: true, and make accepts followPodcast (see routes_cards_create.py).
GET  /api/admin/podcasts/cards/{slug}      -> {follows, keep, episodeCount, updatedAt, checkedAt, autoUpdate}; 404 unknown card.
  When the card does not follow a podcast, follows and autoUpdate are false and the rest is null.
PUT  /api/admin/podcasts/cards/{slug}/auto {autoUpdate: bool} -> the same view; 404 unknown card or not followed.
  With autoUpdate on, the server reads the feed every few hours and starts the refresh job itself when an episode came out
  since the last time; that job only adds such episodes, in place of the oldest.
POST /api/admin/podcasts/cards/{slug}/refresh -> 201 {jobId}; 404 unknown card or not followed; 409 while a source import runs.
  Job source_id "podcast-refresh". results is one entry: {itemId: slug, title, slug, status: "same", message: "No new episodes
  yet.", added: 0}, or {..., status: "refreshed", added}, or {itemId, title, status: "error", message} (the card is unchanged).
DELETE /api/admin/podcasts/cards/{slug}/follow -> 204; the card stays as it is.
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from . import abs_import, card_refresh, podcasts, sources
from .archives import get_card_by_slug
from .auth import require_admin
from .db import get_db, log_activity

router = APIRouter(tags=["podcasts"])
BUSY = "A source import is already running. Wait for it to finish or cancel it."


class FeedIn(BaseModel):
    url: str = Field(min_length=1, max_length=2000)


class ImportIn(FeedIn):
    episodes: list[str] = Field(min_length=1, max_length=podcasts.MAX_IMPORT)


class AutoIn(BaseModel):
    auto_update: bool = Field(alias="autoUpdate")


def _fail(exc: sources.SourceError) -> HTTPException:
    return HTTPException(status_code=exc.status, detail=str(exc))


def _log(event: str, admin: dict[str, Any], **details: Any) -> None:
    log_activity(event, user_id=admin["id"], username=admin["username"], client_name="Web", details=details)


@router.get("/api/admin/podcasts/search")
async def search(q: str = Query("", max_length=200), admin: dict[str, Any] = Depends(require_admin)):
    try:
        return await podcasts.search(q)
    except sources.SourceError as exc:
        if exc.status < 500:
            raise _fail(exc) from None
        return JSONResponse(status_code=502, content={"detail": str(exc), "error": str(exc), "results": [], "page": 1, "hasMore": False})


@router.post("/api/admin/podcasts/feed")
async def feed(body: FeedIn, admin: dict[str, Any] = Depends(require_admin)):
    try:
        return podcasts.public_view(await podcasts.read_feed(body.url))
    except sources.SourceError as exc:
        raise _fail(exc) from None


@router.post("/api/admin/podcasts/import", status_code=201)
async def import_episodes(body: ImportIn, admin: dict[str, Any] = Depends(require_admin)):
    url = podcasts.clean_url(body.url)
    if not url:
        raise HTTPException(status_code=400, detail="That address is not allowed")
    wanted = list(dict.fromkeys(body.episodes))
    if any(len(e) != 16 or not all(c in "0123456789abcdef" for c in e) for e in wanted):
        raise HTTPException(status_code=422, detail="Unknown episode")
    with get_db() as db:
        if abs_import.running_job(db, "source"):
            raise HTTPException(status_code=409, detail=BUSY)
        job_id = sources.create_job(db, "podcast", podcasts.feed_key(url), admin["id"], {"feedUrl": url, "wanted": wanted})
    sources.start_job(job_id)
    _log("source_import_start", admin, job=job_id, source="podcast")
    return {"jobId": job_id}


def _card(slug: str) -> dict[str, Any]:
    """The card, or 404. A card that is gone takes its row with it."""
    card = get_card_by_slug(slug)
    if not card:
        with get_db() as db:
            card_refresh.forget(db, slug)
        raise HTTPException(status_code=404, detail="Card not found")
    return card


@router.get("/api/admin/podcasts/cards/{slug}")
def card_status(slug: str, admin: dict[str, Any] = Depends(require_admin)):
    _card(slug)
    with get_db() as db:
        return card_refresh.status(db, slug)


@router.post("/api/admin/podcasts/cards/{slug}/refresh", status_code=201)
async def refresh(slug: str, admin: dict[str, Any] = Depends(require_admin)):
    _card(slug)
    with get_db() as db:
        if not card_refresh.get_row(db, slug):
            raise HTTPException(status_code=404, detail="This card doesn't follow a podcast")
        if abs_import.running_job(db, "source"):
            raise HTTPException(status_code=409, detail=BUSY)
        job_id = sources.create_job(db, "podcast-refresh", slug, admin["id"])
    sources.start_job(job_id)
    _log("podcast_refresh_start", admin, job=job_id, card=slug)
    return {"jobId": job_id}


@router.put("/api/admin/podcasts/cards/{slug}/auto")
def set_auto_update(slug: str, body: AutoIn, admin: dict[str, Any] = Depends(require_admin)):
    _card(slug)
    with get_db() as db:
        if not card_refresh.set_auto(db, slug, body.auto_update):
            raise HTTPException(status_code=404, detail="This card doesn't follow a podcast")
        view = card_refresh.status(db, slug)
    _log("podcast_auto_update", admin, card=slug, on=body.auto_update)
    return view


@router.delete("/api/admin/podcasts/cards/{slug}/follow", status_code=204)
def stop_following(slug: str, admin: dict[str, Any] = Depends(require_admin)):
    _card(slug)
    with get_db() as db:
        card_refresh.forget(db, slug)
    _log("podcast_unfollow", admin, card=slug)
    return Response(status_code=204)
