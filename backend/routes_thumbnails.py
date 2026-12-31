"""Scaled-down WebP cover thumbnail routes, backed by DATA_DIR/metadata/thumbnails."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse

from . import collection_store, thumbnails
from .archives import get_card_by_slug
from .auth import require_user
from .db import get_db
from .parental import check_card, wants_all

router = APIRouter(tags=["thumbnails"])

_NOSNIFF = {"X-Content-Type-Options": "nosniff"}


def _cache_headers(expected_ver: str | None, requested_ver: str | None) -> dict[str, str]:
    if expected_ver and requested_ver == expected_ver:
        return {"Cache-Control": "private, max-age=31536000, immutable", **_NOSNIFF}
    return {"Cache-Control": "private, max-age=3600", **_NOSNIFF}


@router.get("/api/thumbnails/cards/{slug}")
async def card_thumbnail(
    slug: str,
    request: Request,
    v: str | None = Query(default=None),
    user: dict[str, Any] = Depends(require_user),
):
    card = await run_in_threadpool(get_card_by_slug, slug)
    card = check_card(user, card, "Picture not found", wants_all(user, request))
    src = thumbnails.cover_file_for_url(card.get("coverUrl"))
    if not src:
        raise HTTPException(status_code=404, detail="Picture not found")
    expected_ver = thumbnails.thumb_version("card", slug, src)
    thumb = await run_in_threadpool(thumbnails.ensure_thumb, "card", slug, src)
    if not thumb:
        raise HTTPException(status_code=404, detail="Picture not found")
    return FileResponse(thumb, media_type="image/webp", headers=_cache_headers(expected_ver, v))


@router.get("/api/thumbnails/collections/{col_id}")
async def collection_thumbnail(
    col_id: str,
    v: str | None = Query(default=None),
    user: dict[str, Any] = Depends(require_user),
):
    if not col_id.isdigit():
        raise HTTPException(status_code=404, detail="Picture not found")
    with get_db() as db:
        row = db.execute("SELECT id, art FROM collections WHERE id = ? AND art IS NOT NULL", (int(col_id),)).fetchone()
    if not row:
        raise HTTPException(status_code=404, detail="Picture not found")
    if not await run_in_threadpool(collection_store.can_see, user, str(row["id"])):
        raise HTTPException(status_code=404, detail="Picture not found")
    src = collection_store.art_path(row["art"])
    if not src:
        raise HTTPException(status_code=404, detail="Picture not found")
    expected_ver = thumbnails.thumb_version("col", col_id, src)
    thumb = await run_in_threadpool(thumbnails.ensure_thumb, "col", col_id, src)
    if not thumb:
        raise HTTPException(status_code=404, detail="Picture not found")
    return FileResponse(thumb, media_type="image/webp", headers=_cache_headers(expected_ver, v))
