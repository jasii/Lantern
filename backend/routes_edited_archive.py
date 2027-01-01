"""Download a card with the edits made in Lantern. See edited_archive.py. The stored file is GET /archives/{filename}."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse

from . import abs_cards, edited_archive
from .abs_export import ExportError
from .archives import get_card_by_slug
from .auth import get_client_ip, require_unlocked
from .clients import identify_client
from .db import log_activity
from .routes_library import check_card_download, check_downloads_on

router = APIRouter(tags=["edited-archive"])

NOT_FOUND = "Card not found"


def _job(job_id: str, user: dict[str, Any]) -> tuple[edited_archive.Job, dict[str, Any] | None]:
    """The user's own job and its card, when they may still download it."""
    check_downloads_on()
    job = edited_archive.get_job(job_id, user["id"])
    if not job:
        raise HTTPException(status_code=404, detail="Download not found")
    card = get_card_by_slug(job.slug)
    check_card_download(user, card, NOT_FOUND)
    return job, card


@router.post("/api/cards/{slug}/edited-archive")
def start_copy(slug: str, user: dict[str, Any] = Depends(require_unlocked)):
    check_downloads_on()
    card = get_card_by_slug(slug)
    check_card_download(user, card, NOT_FOUND)
    if not card or card.get("source") == abs_cards.SOURCE_NAME:
        raise HTTPException(status_code=404, detail=NOT_FOUND)
    try:
        job = edited_archive.start(card, user["id"])
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail=NOT_FOUND) from None
    except ExportError as err:
        raise HTTPException(status_code=507, detail=str(err)) from None
    return {"jobId": job.id}


@router.get("/api/edited-archives/{job_id}")
def copy_status(job_id: str, user: dict[str, Any] = Depends(require_unlocked)):
    return _job(job_id, user)[0].public()


@router.post("/api/edited-archives/{job_id}/cancel")
def copy_cancel(job_id: str, user: dict[str, Any] = Depends(require_unlocked)):
    job = _job(job_id, user)[0]
    edited_archive.cancel_job(job)
    return job.public()


@router.get("/api/edited-archives/{job_id}/download")
def copy_download(job_id: str, request: Request, user: dict[str, Any] = Depends(require_unlocked)):
    job, card = _job(job_id, user)
    path = job.path
    if job.status != "done" or not path or not path.is_file():
        raise HTTPException(status_code=409, detail="The download is not ready")
    log_activity(
        "download_7z",
        user_id=user["id"],
        username=user["username"],
        card_slug=job.slug,
        card_title=card["card"].get("Title") if card else job.file_name,
        client_name=identify_client(request)[0],
        ip_address=get_client_ip(request),
        details={"filename": job.file_name, "bytes": job.size, "edited": True},
    )
    return FileResponse(path, media_type="application/x-7z-compressed", filename=job.file_name)
