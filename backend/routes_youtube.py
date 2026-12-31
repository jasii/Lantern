"""Server admin: YouTube audio into a card draft, through the helper container (ytdl/).

All routes need the server admin (403 for anyone else). JSON uses camelCase. Times are epoch seconds; unknown values are null.

GET  /api/admin/youtube/status     -> {configured, available, version, latest, checkedAt, updatedAt, autoUpdate, previous, busy,
  problem, blockedUntil}. configured: YTDL_URL is set; available: the helper answered within 3 seconds.
POST /api/admin/youtube/update     -> 202 the status with busy "update"; 409 while busy; 503 when the helper isn't running.
POST /api/admin/youtube/rollback   -> 202 the status with busy "rollback"; 409 while busy or with no earlier version.
PUT  /api/admin/youtube/auto-update {enabled} -> the status.
POST /api/admin/youtube/list   {url} -> {kind: "video"|"playlist", title, author, description, coverUrl,
  videos: [{id, title, author, duration, available, reason}], more}. 300 videos at most.
  400 not a YouTube link, 404 nothing there, 422 a private list or a channel, 502/503 YouTube or the helper.
GET  /api/admin/youtube/thumb/{videoId} -> the picture of a video, so the browser never talks to YouTube; 404 without one.
POST /api/admin/youtube/import {url, videos: [id, 1..300]} -> 201 {jobId}; 409 while any source import runs.
  The job is a source import (see routes_sources.py) with source_id "youtube": tracks in the order of the playlist, the track
  title is the video's tidied title, prefill is the title, channel, description and picture. Failed files, retry and cancel
  work as for the other sources. A running job may have note (why it is slow).
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Response
from pydantic import BaseModel, Field

from . import abs_import, sources, youtube
from .auth import require_admin
from .db import get_db, log_activity

router = APIRouter(tags=["youtube"])
BUSY = "A source import is already running. Wait for it to finish or cancel it."


class LinkIn(BaseModel):
    url: str = Field(min_length=1, max_length=2000)


class ImportIn(LinkIn):
    videos: list[str] = Field(min_length=1, max_length=youtube.MAX_IMPORT)


class AutoIn(BaseModel):
    enabled: bool


def _fail(exc: sources.SourceError) -> HTTPException:
    return HTTPException(status_code=exc.status, detail=str(exc))


def _log(event: str, admin: dict[str, Any], **details: Any) -> None:
    log_activity(event, user_id=admin["id"], username=admin["username"], client_name="Web", details=details)


@router.get("/api/admin/youtube/status")
async def status(admin: dict[str, Any] = Depends(require_admin)):
    return await youtube.status()


async def _change(what: str, admin: dict[str, Any]) -> dict[str, Any]:
    try:
        view = youtube.status_view(await youtube.call("POST", f"/{what}", timeout=10.0))
    except sources.SourceError as exc:
        raise _fail(exc) from None
    _log(f"youtube_{what}", admin)
    return view


@router.post("/api/admin/youtube/update", status_code=202)
async def update(admin: dict[str, Any] = Depends(require_admin)):
    return await _change("update", admin)


@router.post("/api/admin/youtube/rollback", status_code=202)
async def rollback(admin: dict[str, Any] = Depends(require_admin)):
    return await _change("rollback", admin)


@router.put("/api/admin/youtube/auto-update")
async def auto_update(body: AutoIn, admin: dict[str, Any] = Depends(require_admin)):
    try:
        return youtube.status_view(await youtube.call("PUT", "/auto-update", {"enabled": body.enabled}, timeout=10.0))
    except sources.SourceError as exc:
        raise _fail(exc) from None


@router.post("/api/admin/youtube/list")
async def listing(body: LinkIn, admin: dict[str, Any] = Depends(require_admin)):
    try:
        return youtube.public_view(await youtube.read(body.url))
    except sources.SourceError as exc:
        raise _fail(exc) from None


@router.get("/api/admin/youtube/thumb/{video_id}")
async def thumb(video_id: str, admin: dict[str, Any] = Depends(require_admin)):
    data = await youtube.picture(video_id)
    if not data:
        raise HTTPException(status_code=404, detail="No picture")
    return Response(data, media_type="image/jpeg", headers={"Cache-Control": "private, max-age=86400"})


@router.post("/api/admin/youtube/import", status_code=201)
async def start_import(body: ImportIn, admin: dict[str, Any] = Depends(require_admin)):
    try:
        item_id = youtube.link_id(body.url)
    except sources.SourceError as exc:
        raise _fail(exc) from None
    if any(not youtube.VIDEO_ID.fullmatch(v) for v in body.videos):
        raise HTTPException(status_code=422, detail="That video list isn't right")
    if not youtube.base_url():
        raise HTTPException(status_code=503, detail=youtube.NOT_RUNNING)
    with get_db() as db:
        if abs_import.running_job(db, "source"):
            raise HTTPException(status_code=409, detail=BUSY)
        job_id = sources.create_job(
            db, "youtube", item_id, admin["id"], {"url": body.url.strip(), "wanted": list(dict.fromkeys(body.videos))}
        )
    sources.start_job(job_id)
    _log("youtube_import_start", admin, job=job_id, item=item_id)
    return {"jobId": job_id}
