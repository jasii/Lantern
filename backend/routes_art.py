"""Server admin: make a card or collection picture with the AI image provider, preview it, then apply it."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from . import image_gen
from .auth import require_admin
from .db import log_activity
from .routes_card_details import shown_card

router = APIRouter(tags=["art"])


class GenerateBody(BaseModel):
    extra: str | None = Field(default=None, max_length=image_gen.MAX_EXTRA)


class ApplyBody(BaseModel):
    previewId: str = Field(max_length=100)


async def _generate(kind: str, key: str, body: GenerateBody | None, admin: dict[str, Any]) -> dict[str, Any]:
    try:
        preview_id, _ = await run_in_threadpool(image_gen.generate_preview, kind, key, (body.extra if body else None) or "")
    except image_gen.ImageGenError as exc:
        raise HTTPException(exc.status, str(exc)) from None
    log_activity("art_generate", user_id=admin["id"], username=admin["username"], client_name="Web", details={"kind": kind})
    return {"previewId": preview_id, "url": image_gen.preview_url(preview_id)}


async def _apply(kind: str, key: str, body: ApplyBody, admin: dict[str, Any]) -> dict[str, Any]:
    try:
        out = await run_in_threadpool(image_gen.apply_preview, kind, key, body.previewId, admin)
    except image_gen.ImageGenError as exc:
        raise HTTPException(exc.status, str(exc)) from None
    return {"card": shown_card(out["card"])} if kind == "card" else out


@router.get("/api/admin/art-previews/{name}")
def preview_file(name: str, _admin: dict[str, Any] = Depends(require_admin)):
    preview_id = name.removesuffix(".jpg")
    path = image_gen.preview_path(preview_id) if name.endswith(".jpg") else None
    if path is None:
        raise HTTPException(404, "That picture has expired")
    return FileResponse(path, media_type="image/jpeg", headers={"Cache-Control": "private, no-store", "X-Content-Type-Options": "nosniff"})


@router.post("/api/admin/cards/{slug}/art/generate")
async def generate_card_art(slug: str, body: GenerateBody | None = None, admin: dict[str, Any] = Depends(require_admin)):
    return await _generate("card", slug, body, admin)


@router.post("/api/admin/cards/{slug}/art/apply")
async def apply_card_art(slug: str, body: ApplyBody, admin: dict[str, Any] = Depends(require_admin)):
    return await _apply("card", slug, body, admin)


@router.post("/api/admin/collections/{key:path}/art/generate")
async def generate_collection_art(key: str, body: GenerateBody | None = None, admin: dict[str, Any] = Depends(require_admin)):
    return await _generate("collection", key, body, admin)


@router.post("/api/admin/collections/{key:path}/art/apply")
async def apply_collection_art(key: str, body: ApplyBody, admin: dict[str, Any] = Depends(require_admin)):
    return await _apply("collection", key, body, admin)
