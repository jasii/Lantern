"""Server admin: a printable PDF sheet of card pictures.

Needs the server admin (403 for anyone else), like /api/admin/cards.

POST /api/admin/print-sheet   JSON {slugs: [string] (1 to 90, in print order; a slug may repeat to print a card twice),
                                    paper: "letter" | "a4" (default "letter"), cropMarks: bool (default true)}
  -> 200 application/pdf (attachment lantern-cards.pdf), X-Page-Count header with the number of pages
  Each card is 54 x 85.6 mm (the size of a bank card), three across and three down on each page (nine per page), centred,
  touching each other, in the order of the slugs; the last page may be partly empty. The picture is the card's picture (the
  one GET /api/card-art/... or /cache/... gives) scaled to fill the card shape, cropped at the edges when it is a different shape.
  A card with no picture shows its title on a plain card. cropMarks draws short lines in the page margin at every cut line.
  Print at 100% / "actual size", not "fit to page".
  Errors: 404 {detail} naming the slugs that do not exist, 422 bad body or more than 90 cards.
"""
from __future__ import annotations

import asyncio
from typing import Any, Literal

from fastapi import APIRouter, Depends, HTTPException
from fastapi.responses import Response
from pydantic import BaseModel, ConfigDict, Field

from . import archives, print_sheet
from .auth import require_admin
from .db import log_activity

router = APIRouter(tags=["print-sheet"])


class SheetIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    slugs: list[str] = Field(min_length=1, max_length=print_sheet.MAX_CARDS)
    paper: Literal["letter", "a4"] = "letter"
    crop_marks: bool = Field(default=True, alias="cropMarks")


def _cover_path(url: str | None):
    from .mcp_server import _cover_file

    return _cover_file(url)


def _render(cards: list[tuple[Any, str]], paper: str, crop_marks: bool) -> tuple[bytes, int]:
    return print_sheet.build_pdf(cards, paper, crop_marks)


@router.post("/api/admin/print-sheet")
async def make_sheet(body: SheetIn, admin: dict[str, Any] = Depends(require_admin)):
    library = {c["slug"]: c for c in archives.build_library()}
    missing = [s for s in dict.fromkeys(body.slugs) if s not in library]
    if missing:
        raise HTTPException(status_code=404, detail="Card not found: " + ", ".join(m[:80] for m in missing[:10]))
    cards = [(_cover_path(library[s].get("coverUrl")), library[s].get("title") or s) for s in body.slugs]
    pdf, pages = await asyncio.to_thread(_render, cards, body.paper, body.crop_marks)
    log_activity("print_sheet", user_id=admin["id"], username=admin["username"], client_name="Web",
                 details={"cards": len(cards), "pages": pages, "paper": body.paper})
    return Response(
        pdf,
        media_type="application/pdf",
        headers={"Content-Disposition": 'attachment; filename="lantern-cards.pdf"', "X-Page-Count": str(pages), "Cache-Control": "no-store"},
    )
