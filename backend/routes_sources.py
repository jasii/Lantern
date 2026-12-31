"""Server admin: find free audio (LibriVox, Internet Archive) and import it into a card draft.

All routes need the server admin (403 for anyone else), like /api/admin/cards. JSON uses camelCase. Only public-domain or openly
licensed audio can be reached (see sources.py for the download rules: https, allowed hosts only, no private addresses).

GET /api/admin/sources/search?source=librivox|archive&q=...&page=1
  -> {results: [Result], page, hasMore}
  Result = {id, source, title, author, description, language, duration (seconds or null), coverUrl (https URL or null),
            trackCount (or null)}
  librivox matches titles that start with q; archive matches title or author in items of the LibriVox collection or with a
  public-domain / Creative Commons license. 20 results a page, page starts at 1. Answers are kept 5 minutes in memory.
  Errors: 400 unknown source or empty q; 502 {detail, error, results: [], page, hasMore: false} when the source is down,
  slow or sends something unreadable.
POST /api/admin/sources/import   JSON {source: "librivox" | "archive", id}   -> 201 {jobId}
  Starts a background job, one at a time (409 while another source import runs): downloads the item's audio files (1 GB per file,
  4 GB and 300 files per card, audio content types only) into a new card draft, then fetches the cover as the draft's uploaded
  cover. 422 for a bad id (LibriVox ids are numbers, Archive ids are letters, digits and . _ -).
  An Archive item that is not in the LibriVox collection and has no public-domain / Creative Commons license is refused by the job.

The job is the import's job: the same row, list and routes, with kind "source" (source_id is "librivox" or "archive").
GET  /api/admin/abs-import/jobs/{jobId}            status "running" | "done" | "cancelled" | "interrupted", total, done
                                                    (total is the number of files plus one; done counts downloaded files),
                                                    results
POST /api/admin/abs-import/jobs/{jobId}/cancel     stops the download and deletes the draft
  When the job is done, results is one entry:
    {itemId, title, status: "created", draftId, prefill: {title, author, description, language, coverUrl}, failed}
  or {itemId, title, status: "error", message}. failed is [{title, message}], empty when nothing did: one file that fails does
  not fail the job. When no file worked the error entry also has failed and canRetry: true. prefill.coverUrl is /api/admin/cards/drafts/{draftId}/cover, or null when the
  source had no usable picture. The draft is the one of POST /api/admin/cards/drafts: open the Create screen on draftId, then
  review the tracks and use POST /api/admin/cards/drafts/{draftId}/make. Unused drafts are deleted after 24 hours.
  Once the draft is being made, or gone (made into a card, or deleted), the entry has no draftId, prefill or failed.

POST /api/admin/sources/jobs/{jobId}/retry         -> 201 {jobId}: a new job that downloads only the failed files into the same
  draft (a new one when nothing worked), in their places in the track order when the draft's tracks were not changed since, else
  at the end. Same result shape: same draftId and prefill, new failed. Also for podcast imports (routes_podcasts.py) and YouTube ones (routes_youtube.py).
  404 unknown job; 409 when a source import is running, nothing failed (or it was retried already), or the draft is gone or
  being made.
"""
from __future__ import annotations

from typing import Any, Literal

from fastapi import APIRouter, Depends, HTTPException, Query
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from . import abs_import, sources
from .auth import require_admin
from .db import get_db, log_activity

router = APIRouter(tags=["sources"])


class ImportIn(BaseModel):
    source: Literal["librivox", "archive"]
    id: str = Field(min_length=1, max_length=100, pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]*$")


@router.get("/api/admin/sources/search")
async def search_sources(
    source: str = Query(...),
    q: str = Query("", max_length=200),
    page: int = Query(1, ge=1, le=500),
    admin: dict[str, Any] = Depends(require_admin),
):
    try:
        return await sources.search(source, q, page)
    except sources.SourceError as exc:
        if exc.status < 500:
            raise HTTPException(status_code=exc.status, detail=str(exc)) from None
        return JSONResponse(status_code=502, content={"detail": str(exc), "error": str(exc), "results": [], "page": page, "hasMore": False})


@router.post("/api/admin/sources/import", status_code=201)
async def import_source(body: ImportIn, admin: dict[str, Any] = Depends(require_admin)):
    pattern = sources.LIBRIVOX_ID if body.source == "librivox" else sources.ARCHIVE_ID
    if not pattern.fullmatch(body.id):
        raise HTTPException(status_code=422, detail="That is not a valid id for this source")
    with get_db() as db:
        if abs_import.running_job(db, "source"):
            raise HTTPException(status_code=409, detail="A source import is already running. Wait for it to finish or cancel it.")
        job_id = sources.create_job(db, body.source, body.id, admin["id"])
    sources.start_job(job_id)
    log_activity("source_import_start", user_id=admin["id"], username=admin["username"], client_name="Web",
                 details={"job": job_id, "source": body.source, "item": body.id})
    return {"jobId": job_id}


@router.post("/api/admin/sources/jobs/{job_id}/retry", status_code=201)
async def retry_import(job_id: str, admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        try:
            new_id = sources.create_retry(db, job_id, admin["id"])
        except sources.SourceError as exc:
            raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    sources.start_job(new_id)
    log_activity("source_import_start", user_id=admin["id"], username=admin["username"], client_name="Web",
                 details={"job": new_id, "retryOf": job_id})
    return {"jobId": new_id}
