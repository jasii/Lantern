"""Server admin: Audiobookshelf servers to read from, and browsing their libraries.

Not to be confused with routes_abs.py, where Lantern poses as an Audiobookshelf server for ABS apps.
Everything here talks to a remote server with a key that is kept in the database and never sent back.
"""
from __future__ import annotations

import time
from typing import Any, Awaitable, Callable, TypeVar

from fastapi import APIRouter, Depends, HTTPException, Query, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, StreamingResponse
from fastapi.routing import APIRoute
from pydantic import BaseModel, ConfigDict, Field, field_validator

from . import abs_cards
from . import abs_source_client as remote
from . import abs_sources as store
from .abs_source_client import AbsError
from .auth import require_admin
from .db import get_db, log_activity



class _NoEchoRoute(APIRoute):
    """Validation errors normally repeat the offending input, which here can be the API key (or a body holding it).
    These routes answer with the location and message only."""

    def get_route_handler(self) -> Callable[[Request], Awaitable[Response]]:
        original = super().get_route_handler()

        async def handler(request: Request) -> Response:
            try:
                return await original(request)
            except RequestValidationError as exc:
                detail = [{"type": e.get("type"), "loc": list(e.get("loc", ())), "msg": e.get("msg")} for e in exc.errors()]
                return JSONResponse(status_code=422, content={"detail": detail})

        return handler


router = APIRouter(tags=["abs-sources"], route_class=_NoEchoRoute)

T = TypeVar("T")
MAX_KEY = 2000
CACHE_TTL = 60.0

# Full lists fetched for a search or the "already added" filter, kept briefly so paging through them is cheap.
_cache: dict[tuple, tuple[float, Any]] = {}


def _forget(source_id: str) -> None:
    for key in [k for k in _cache if k[0] == source_id]:
        del _cache[key]


async def _cached(source: dict[str, str], key: tuple, fn: Callable[..., Awaitable[T]], *args: Any, **kwargs: Any) -> T:
    full = (source["id"], *key)
    hit = _cache.get(full)
    if hit and time.monotonic() - hit[0] < CACHE_TTL:
        return hit[1]
    value = await _call(source, fn, *args, **kwargs)
    _cache[full] = (time.monotonic(), value)
    return value


class SourceIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    name: str = Field(min_length=1, max_length=60)
    base_url: str = Field(alias="baseUrl", max_length=300)
    api_key: str = Field(alias="apiKey")

    @field_validator("name")
    @classmethod
    def _name(cls, v: str) -> str:
        v = v.strip()
        if not v:
            raise ValueError("Give the server a name")
        return v

    @field_validator("base_url")
    @classmethod
    def _url(cls, v: str) -> str:
        return remote.normalize_url(v)

    @field_validator("api_key")
    @classmethod
    def _key(cls, v: str) -> str:
        v = v.strip()
        if not v:
            raise ValueError("The API key can't be empty")
        if len(v) > MAX_KEY:
            raise ValueError("The API key is too long")
        return v


class SourcePatch(BaseModel):
    """Any field left out stays as it is. The key is write-only: leave it out, or empty, to keep the stored one."""

    model_config = ConfigDict(populate_by_name=True)

    name: str | None = Field(default=None, max_length=60)
    base_url: str | None = Field(default=None, alias="baseUrl", max_length=300)
    api_key: str | None = Field(default=None, alias="apiKey")

    @field_validator("name")
    @classmethod
    def _name(cls, v: str | None) -> str | None:
        if v is None:
            return None
        v = v.strip()
        if not v:
            raise ValueError("Give the server a name")
        return v

    @field_validator("base_url")
    @classmethod
    def _url(cls, v: str | None) -> str | None:
        return None if v is None else remote.normalize_url(v)

    @field_validator("api_key")
    @classmethod
    def _key(cls, v: str | None) -> str | None:
        v = (v or "").strip()
        if len(v) > MAX_KEY:
            raise ValueError("The API key is too long")
        return v or None


def _log(event: str, admin: dict[str, Any], **details: Any) -> None:
    # Never put the key (or the address) in here.
    log_activity(event, user_id=admin["id"], username=admin["username"], client_name="Web", details=details)


def _source(source_id: str) -> dict[str, str]:
    with get_db() as db:
        row = store.get(db, source_id)
    if not row:
        raise HTTPException(status_code=404, detail="Server not found")
    return {"id": row["id"], "base_url": row["base_url"], "api_key": row["api_key"]}


async def _call(source: dict[str, str], fn: Callable[..., Awaitable[T]], *args: Any, **kwargs: Any) -> T:
    """Runs a remote call. A failure becomes a 502 (not 401: that would log the admin out) and is remembered."""
    try:
        result = await fn(source["base_url"], source["api_key"], *args, **kwargs)
    except AbsError as err:
        message = str(err)
        with get_db() as db:
            store.record_result(db, source["id"], message)
        raise HTTPException(status_code=502, detail=message) from None
    with get_db() as db:
        store.record_result(db, source["id"], None)
    return result


# --- servers -------------------------------------------------------------------------------------


@router.get("/api/admin/abs-sources")
def list_sources(admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        return {"sources": [store.public(r) for r in store.all_rows(db)]}


@router.post("/api/admin/abs-sources", status_code=201)
def add_source(body: SourceIn, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        row = store.create(db, body.name, body.base_url, body.api_key)
        out = store.public(row)
    _log("abs_source_add", admin, source=out["id"])
    return out


@router.patch("/api/admin/abs-sources/{source_id}")
def edit_source(source_id: str, body: SourcePatch, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        row = store.get(db, source_id)
        if not row:
            raise HTTPException(status_code=404, detail="Server not found")
        name = body.name if body.name is not None else row["name"]
        url = body.base_url if body.base_url is not None else row["base_url"]
        if url != row["base_url"] and body.api_key is None:
            # The stored key is only for the server it was given for; a new address could be anyone's.
            raise HTTPException(status_code=400, detail="The address changed. Enter the API key again.")
        key = body.api_key if body.api_key is not None else row["api_key"]
        # A new address or key invalidates what was learned from the old one.
        changed = url != row["base_url"] or key != row["api_key"]
        db.execute("UPDATE abs_sources SET name = ?, base_url = ?, api_key = ? WHERE id = ?", (name, url, key, source_id))
        if changed:
            db.execute("UPDATE abs_sources SET last_ok_at = NULL, last_error = NULL WHERE id = ?", (source_id,))
        out = store.public(store.get(db, source_id))
    _forget(source_id)
    _log("abs_source_edit", admin, source=source_id)
    return out


@router.delete("/api/admin/abs-sources/{source_id}")
def remove_source(source_id: str, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        if not store.get(db, source_id):
            raise HTTPException(status_code=404, detail="Server not found")
        # Its cards go with it; clean up after each (shares, collections, cover folders) before the cascade.
        for row in db.execute("SELECT slug FROM abs_cards WHERE source_id = ?", (source_id,)).fetchall():
            abs_cards.delete_abs_card(db, row["slug"])
        db.execute("DELETE FROM abs_sources WHERE id = ?", (source_id,))
    _forget(source_id)
    _log("abs_source_remove", admin, source=source_id)
    return {"ok": True}


@router.post("/api/admin/abs-sources/{source_id}/test")
async def test_source(source_id: str, admin: dict[str, Any] = Depends(require_admin)):
    """Always answers 200: a server that can't be reached is a result, not a failure of this request."""
    source = _source(source_id)
    try:
        who = await remote.check_connection(source["base_url"], source["api_key"])
    except AbsError as err:
        with get_db() as db:
            store.record_result(db, source_id, str(err))
            out = store.public(store.get(db, source_id))
        return {"ok": False, "error": str(err), "source": out}
    with get_db() as db:
        store.record_result(db, source_id, None)
        out = store.public(store.get(db, source_id))
    return {"ok": True, "username": who["username"], "source": out}


# --- browsing ------------------------------------------------------------------------------------


@router.get("/api/admin/abs-sources/{source_id}/libraries")
async def source_libraries(source_id: str, admin: dict[str, Any] = Depends(require_admin)):
    return {"libraries": await _call(_source(source_id), remote.libraries)}


@router.get("/api/admin/abs-sources/{source_id}/libraries/{library_id}/filters")
async def library_filters(source_id: str, library_id: str, admin: dict[str, Any] = Depends(require_admin)):
    return await _call(_source(source_id), remote.filter_data, library_id)


def _mark(items: list[dict[str, Any]], source_id: str, links: dict[str, str]) -> list[dict[str, Any]]:
    items = [{k: v for k, v in i.items() if k not in ("authors", "seriesNames")} for i in items]
    for item in items:
        item["added"] = item["id"] in links
        item["cardSlug"] = links.get(item["id"])
        item["coverUrl"] = f"/api/admin/abs-sources/{source_id}/items/{item['id']}/cover"
    return items


@router.get("/api/admin/abs-sources/{source_id}/libraries/{library_id}/items")
async def library_items(
    source_id: str,
    library_id: str,
    page: int = Query(1, ge=1),
    limit: int = Query(24, ge=1, le=96),
    q: str = Query("", max_length=200),
    sort: str = Query("title"),
    desc: bool = False,
    author: str = Query("", max_length=100),
    series: str = Query("", max_length=100),
    added: str = Query("all", pattern="^(all|added|new)$"),
    admin: dict[str, Any] = Depends(require_admin),
):
    """A page of books (pages count from 1).

    A plain browse is paged by Audiobookshelf itself. A search, or the "already added" filter, which Audiobookshelf
    can't do, is worked out here from the full result list and paged locally.
    """
    if author and series:
        raise HTTPException(status_code=422, detail="Filter by an author or a series, not both")
    source = _source(source_id)
    with get_db() as db:
        links = store.linked(db, source_id)
    query = q.strip()
    if not query and added == "all":
        data = await _call(source, remote.list_items, library_id, page=page - 1, limit=limit, sort=sort, desc=desc, author_id=author, series_id=series)
        return {"items": _mark(data["items"], source_id, links), "total": data["total"], "page": page, "limit": limit, "truncated": False}

    truncated = False
    if query:
        items, truncated = await _cached(source, ("search", library_id, query.lower()), remote.search_items, library_id, query)
        if author or series:
            names = await _cached(source, ("filters", library_id), remote.filter_data, library_id)
            # Exact names, so "Ann" doesn't match "Joanne".
            if author:
                wanted = next((a["name"] for a in names["authors"] if a["id"] == author), "").lower()
                items = [i for i in items if wanted and wanted in [a.lower() for a in i["authors"]]]
            else:
                wanted = next((s["name"] for s in names["series"] if s["id"] == series), "").lower()
                items = [i for i in items if wanted and wanted in [n.lower() for n in i["seriesNames"]]]
    else:
        everything = await _cached(
            source, ("all", library_id, sort, desc, author, series), remote.list_items, library_id, page=0, limit=0, sort=sort, desc=desc, author_id=author, series_id=series
        )
        items = everything["items"]
    if added == "added":
        items = [i for i in items if i["id"] in links]
    elif added == "new":
        items = [i for i in items if i["id"] not in links]
    start = (page - 1) * limit
    return {"items": _mark(items[start : start + limit], source_id, links), "total": len(items), "page": page, "limit": limit, "truncated": truncated}


@router.get("/api/admin/abs-sources/{source_id}/items/{item_id}")
async def item_detail(source_id: str, item_id: str, admin: dict[str, Any] = Depends(require_admin)):
    source = _source(source_id)
    detail = await _call(source, remote.get_item, item_id)
    with get_db() as db:
        slug = store.linked(db, source_id).get(item_id)
    detail["added"] = slug is not None
    detail["cardSlug"] = slug
    detail["coverUrl"] = f"/api/admin/abs-sources/{source_id}/items/{item_id}/cover"
    return detail


@router.get("/api/admin/abs-sources/{source_id}/items/{item_id}/cover")
async def item_cover(source_id: str, item_id: str, admin: dict[str, Any] = Depends(require_admin)):
    """The cover, streamed through Lantern: the browser never gets Audiobookshelf's address or key."""
    source = _source(source_id)
    try:
        kind, body = await remote.open_cover(source["base_url"], source["api_key"], item_id)
    except AbsError as err:
        raise HTTPException(status_code=502, detail=str(err)) from None
    headers = {
        "Cache-Control": "private, max-age=3600",
        "X-Content-Type-Options": "nosniff",
        "Content-Security-Policy": "default-src 'none'",
    }
    return StreamingResponse(body, media_type=kind, headers=headers)
