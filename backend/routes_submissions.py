"""Cards waiting for the server admin: the family's own list, and the admin's review, listening and decision.

JSON uses camelCase. The rules and files are in submissions.py. Listening writes no history, progress or statistics.

GET    /api/family/card-submissions              a parent: the active family's submissions, newest first (50 at most)
  -> {submissions: [{id, kind: "original" | "create" | "share", cardId, title, author, tracks, seconds, bytes,
                     status: "waiting" | "approved" | "declined", createdAt, decidedAt, reason, slug (approved only)}]}
  A "share" submission that is not approved has title and author "" and tracks and seconds 0.
DELETE /api/family/card-submissions/{id}         withdraws a waiting one -> {ok: true}; 404, or 409 once decided

GET    /api/admin/card-submissions               the waiting ones, oldest first
  -> {submissions: [{id, kind, cardId, title, author, tracks, seconds, bytes, status, createdAt, slug (share only),
                     household: {id, name}, submittedBy: {id, name} | null, trackList: [{n, title, seconds}], coverUrl}]}
GET    /api/admin/card-submissions/{id}/cover                 the picture; 404 when there is none
GET    /api/admin/card-submissions/{id}/tracks/{n}/audio      range requests, Cache-Control no-store; ?token= works
POST   /api/admin/card-submissions/{id}/approve  -> {submission: admin shape}; 404, 409, 500
POST   /api/admin/card-submissions/{id}/decline  {reason?: up to 300} -> {submission: admin shape}; 404, 409
"""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from . import submissions
from .archives import build_range_response
from .auth import require_admin, require_household_adult
from .db import get_db, log_activity

router = APIRouter(tags=["card-submissions"])

NOT_FOUND = "Submission not found"


class DeclineIn(BaseModel):
    reason: str = Field(default="", max_length=300)


def _fail(exc: submissions.SubmissionError) -> HTTPException:
    return HTTPException(status_code=exc.status, detail=str(exc))


def _log(event: str, user: dict[str, Any], **details: Any) -> None:
    log_activity(event, user_id=user["id"], username=user["username"], client_name="Web", details=details)


def _waiting(submission_id: str):
    with get_db() as db:
        row = submissions.get(db, submission_id)
    if not row or row["status"] != "waiting":
        raise HTTPException(status_code=404, detail=NOT_FOUND)
    return row


@router.get("/api/family/card-submissions")
def family_submissions(adult: dict[str, Any] = Depends(require_household_adult)):
    with get_db() as db:
        return {"submissions": submissions.family_list(db, adult["household_id"])}


@router.delete("/api/family/card-submissions/{submission_id}")
def withdraw(submission_id: str, adult: dict[str, Any] = Depends(require_household_adult)):
    try:
        submissions.withdraw(submission_id, adult["household_id"])
    except submissions.SubmissionError as exc:
        raise _fail(exc) from None
    _log("card_submission_withdrawn", adult, submission=submission_id)
    return {"ok": True}


@router.get("/api/admin/card-submissions")
def waiting_submissions(admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        rows = db.execute(
            "SELECT * FROM card_submissions WHERE status = 'waiting' ORDER BY created_at, rowid"
        ).fetchall()
        return {"submissions": [submissions.admin_view(db, r) for r in rows]}


@router.get("/api/admin/card-submissions/{submission_id}/cover")
def cover(submission_id: str, admin: dict[str, Any] = Depends(require_admin)):
    path = submissions.cover_path(_waiting(submission_id))
    if not path:
        raise HTTPException(status_code=404, detail="No cover")
    return FileResponse(path, headers={"Cache-Control": "no-store"})


@router.get("/api/admin/card-submissions/{submission_id}/tracks/{number}/audio")
def track_audio(submission_id: str, number: int, request: Request, admin: dict[str, Any] = Depends(require_admin)):
    path = submissions.track_file(_waiting(submission_id), number)
    if not path:
        raise HTTPException(status_code=404, detail="Audio track not found")
    response = build_range_response(request, path)
    response.headers["Cache-Control"] = "no-store"
    return response


def _decided(row) -> dict[str, Any]:
    with get_db() as db:
        return {"submission": submissions.admin_view(db, row)}


@router.post("/api/admin/card-submissions/{submission_id}/approve")
def approve(submission_id: str, admin: dict[str, Any] = Depends(require_admin)):
    try:
        row = submissions.approve(submission_id, admin["id"])
    except submissions.SubmissionError as exc:
        raise _fail(exc) from None
    _log("card_submission_approved", admin, submission=submission_id)
    return _decided(row)


@router.post("/api/admin/card-submissions/{submission_id}/decline")
def decline(submission_id: str, body: DeclineIn | None = None, admin: dict[str, Any] = Depends(require_admin)):
    reason = " ".join((body.reason if body else "").split())
    try:
        row = submissions.decline(submission_id, admin["id"], reason)
    except submissions.SubmissionError as exc:
        raise _fail(exc) from None
    _log("card_submission_declined", admin, submission=submission_id)
    return _decided(row)
