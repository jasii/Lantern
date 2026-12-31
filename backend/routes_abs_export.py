"""Server admin: export an Audiobookshelf card as a .7z like an uploaded card. See abs_export.py."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException
from fastapi.responses import FileResponse
from pydantic import BaseModel

from . import abs_export
from .auth import require_admin
from .db import log_activity

router = APIRouter(tags=["abs-export"])


class ExportRequest(BaseModel):
    mode: str


def _job(job_id: str) -> abs_export.Job:
    job = abs_export.get_job(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Export not found")
    return job


@router.post("/api/admin/abs-cards/{slug}/export", status_code=202)
def start_export(slug: str, body: ExportRequest, admin: dict[str, Any] = Depends(require_admin)):
    try:
        job = abs_export.start_export(slug, body.mode)
    except KeyError:
        raise HTTPException(status_code=404, detail="Card not found") from None
    except ValueError:
        raise HTTPException(status_code=422, detail="Mode must be tracks or files") from None
    except FileExistsError:
        raise HTTPException(status_code=409, detail="This card is already being exported") from None
    except abs_export.ExportError as err:
        raise HTTPException(status_code=507 if "disk" in str(err) else 503, detail=str(err)) from None
    log_activity("abs_card_export", user_id=admin["id"], username=admin["username"], card_slug=slug, client_name="Web", details={"mode": body.mode})
    return {"jobId": job.id}


@router.get("/api/admin/abs-cards/{slug}/export")
def latest_export(slug: str, admin: dict[str, Any] = Depends(require_admin)):
    job = abs_export.latest_job(slug)
    if not job:
        raise HTTPException(status_code=404, detail="No export for this card")
    return job.public()


@router.get("/api/admin/abs-export/jobs/{job_id}")
def job_status(job_id: str, admin: dict[str, Any] = Depends(require_admin)):
    return _job(job_id).public()


@router.post("/api/admin/abs-export/jobs/{job_id}/cancel")
def job_cancel(job_id: str, admin: dict[str, Any] = Depends(require_admin)):
    job = _job(job_id)
    abs_export.cancel_job(job)
    return job.public()


@router.get("/api/admin/abs-export/jobs/{job_id}/download")
def job_download(job_id: str, admin: dict[str, Any] = Depends(require_admin)):
    job = _job(job_id)
    if job.status != "done" or not job.path or not job.path.is_file():
        raise HTTPException(status_code=409, detail="The export is not ready")
    return FileResponse(job.path, media_type="application/x-7z-compressed", filename=job.file_name)
