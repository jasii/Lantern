from __future__ import annotations

import asyncio
from typing import Any

from fastapi import APIRouter, Depends, HTTPException
from fastapi.responses import JSONResponse
from pydantic import BaseModel

from . import abs_import, archives, original_cards, sharing, submissions
from .auth import require_card_adder
from .db import get_db, log_activity
from .routes_abs_sources import _NoEchoRoute

router = APIRouter(tags=["original-cards"], route_class=_NoEchoRoute)


class OriginalCardIn(BaseModel):
    link: str


@router.post("/api/admin/original-cards", status_code=201)
async def add_original_card(body: OriginalCardIn, user: dict[str, Any] = Depends(require_card_adder)):
    link = body.link.strip()
    try:
        card_id = original_cards.card_id_from_link(link)
    except original_cards.OriginalCardError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    family = None if user.get("server_admin") else user["household_id"]
    found = await asyncio.to_thread(original_cards.existing_book, card_id)
    if found:
        visible = not family
        if family:
            with get_db() as db:
                visible = sharing.card_visible(db, family, found["slug"], archives.build_library)
        if visible:
            return JSONResponse(status_code=200, content={"exists": True, "cardId": card_id, **found})
    if family and (waiting := submissions.pending_id(family, card_id)):
        out = {"exists": False, "cardId": card_id, "status": "waiting", "submissionId": waiting}
        return JSONResponse(status_code=200, content=out)
    try:
        with get_db() as db:
            running = abs_import.running_job(db, original_cards.JOB_KIND)
            if running:
                detail = "A card is already being added. Wait for it to finish or cancel it."
                if family and running["household_id"] != family:
                    detail = "The server is busy adding another card. Try again in a few minutes."
                raise HTTPException(status_code=409, detail=detail)
            if family:
                submissions.check_room(db, family)
            job_id = original_cards.create_job(db, card_id, user["id"], family)
    except submissions.SubmissionError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    original_cards.start_job(job_id, link)
    log_activity("original_card_start", user_id=user["id"], username=user["username"], client_name="Web",
                 details={"job": job_id, "card": card_id})
    return {"jobId": job_id, "cardId": card_id}
