"""Server admin: the library of track icons from the uploaded cards. Icons chosen for tracks are served from here too."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query
from fastapi.responses import FileResponse

from . import icon_store
from .archives import build_library
from .auth import require_admin, require_user
from .db import get_db

router = APIRouter(tags=["icons"])


@router.get("/api/admin/icons")
def list_icons(
    q: str = Query(default="", max_length=200),
    page: int = Query(default=1, ge=1),
    page_size: int = Query(default=60, ge=1, le=200),
    _admin: dict[str, Any] = Depends(require_admin),
):
    """Every distinct small icon in the uploaded cards, with up to 5 of the track titles it came from.
    `q` matches those titles; paging starts at page 1."""
    cards = build_library()
    with get_db() as db:
        icon_store.ensure_library(db, cards)
        return icon_store.search(db, q, page, page_size)


@router.get("/api/icons/{icon_id}.png")
def icon_file(icon_id: str, _user: dict[str, Any] = Depends(require_user)):
    path = icon_store.icon_path(icon_id)
    if not path:
        raise HTTPException(404, "Icon not found")
    # The id is the hash of the picture, so it never changes.
    return FileResponse(path, media_type="image/png", headers={"Cache-Control": "private, max-age=31536000, immutable", "X-Content-Type-Options": "nosniff"})
