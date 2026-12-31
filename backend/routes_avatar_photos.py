"""Profile photo endpoints.

Adults of a household set and remove their children's photos and their own; a child cannot change theirs. The server
admin changes anyone's.
Anyone signed in can fetch a photo of themselves or of someone who shares a household with them (the server admin
can fetch any); everyone else gets "not found", the same as for a person with no photo.
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, File, HTTPException, UploadFile
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import Response

from .auth import require_household_adult, require_session_admin, require_unlocked
from .avatar_photos import MAX_BYTES, AvatarError, avatar_path, avatar_url, delete_avatar, save_avatar
from .db import get_db
from .routes_children import managed_child

router = APIRouter(tags=["avatars"])


async def _store(user_id: str, file: UploadFile) -> dict[str, Any]:
    raw = await file.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise HTTPException(status_code=413, detail="Picture is too big (5 MB at most)")
    try:
        await run_in_threadpool(save_avatar, user_id, raw)
    except AvatarError as e:
        raise HTTPException(status_code=400, detail=str(e)) from None
    return {"ok": True, "avatarUrl": avatar_url(user_id)}


@router.put("/api/household/children/{child_id}/avatar-photo")
async def put_child_photo(child_id: str, file: UploadFile = File(...), adult: dict[str, Any] = Depends(managed_child)):
    return await _store(child_id, file)


@router.delete("/api/household/children/{child_id}/avatar-photo")
def delete_child_photo(child_id: str, adult: dict[str, Any] = Depends(managed_child)):
    delete_avatar(child_id)
    return {"ok": True, "avatarUrl": None}


@router.put("/api/me/avatar-photo")
async def put_my_photo(file: UploadFile = File(...), adult: dict[str, Any] = Depends(require_household_adult)):
    return await _store(adult["id"], file)


@router.delete("/api/me/avatar-photo")
def delete_my_photo(adult: dict[str, Any] = Depends(require_household_adult)):
    delete_avatar(adult["id"])
    return {"ok": True, "avatarUrl": None}


def _account(user_id: str) -> None:
    with get_db() as db:
        if not db.execute("SELECT 1 FROM users WHERE id = ?", (user_id,)).fetchone():
            raise HTTPException(status_code=404, detail="User not found")


@router.put("/api/admin/users/{user_id}/avatar-photo")
async def put_account_photo(user_id: str, file: UploadFile = File(...), admin: dict[str, Any] = Depends(require_session_admin)):
    _account(user_id)
    return await _store(user_id, file)


@router.delete("/api/admin/users/{user_id}/avatar-photo")
def delete_account_photo(user_id: str, admin: dict[str, Any] = Depends(require_session_admin)):
    _account(user_id)
    delete_avatar(user_id)
    return {"ok": True, "avatarUrl": None}


def _may_see(viewer: dict[str, Any], user_id: str) -> bool:
    if viewer["id"] == user_id or viewer.get("server_admin"):
        return True
    with get_db() as db:
        return db.execute(
            "SELECT 1 FROM household_members a JOIN household_members b ON a.household_id = b.household_id "
            "WHERE a.user_id = ? AND b.user_id = ? LIMIT 1",
            (viewer["id"], user_id),
        ).fetchone() is not None


@router.get("/api/avatars/{user_id}")
def get_photo(user_id: str, viewer: dict[str, Any] = Depends(require_unlocked)):
    path = avatar_path(user_id)
    if path is None or not _may_see(viewer, user_id):
        raise HTTPException(status_code=404, detail="Not found")
    try:
        stat = path.stat()
        data = path.read_bytes()
    except OSError:
        raise HTTPException(status_code=404, detail="Not found") from None
    etag = f'"{int(stat.st_mtime)}-{stat.st_size}"'
    headers = {"Cache-Control": "private, max-age=3600", "ETag": etag, "X-Content-Type-Options": "nosniff"}
    return Response(data, media_type="image/webp", headers=headers)
