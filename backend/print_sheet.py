"""Printable sheets of card pictures at the real card size, as a PDF made with Pillow (no extra dependency).

A card is 54 x 85.6 mm (CR80, 638 x 1011 px at 300 dpi). Nine cards (3 x 3, touching each other) fill the middle of a Letter
(215.9 x 279.4 mm) or A4 (210 x 297 mm) page. Each page is drawn at 300 dpi and stored in the PDF as a JPEG, so one pixel is
exactly 25.4 / 300 mm. Crop marks are short lines in the page margin, in line with every cut, never over a card.
"""
from __future__ import annotations

import io
from pathlib import Path
from typing import Any

from PIL import Image, ImageDraw, ImageOps

from .cards_create import _font, _wrap

DPI = 300
MM = DPI / 25.4
CARD_W = round(54 * MM)  # 638
CARD_H = round(85.6 * MM)  # 1011
COLUMNS = 3
ROWS = 3
PER_PAGE = COLUMNS * ROWS
MAX_CARDS = 90
PAPERS = {"letter": (2550, 3300), "a4": (2480, 3508)}  # pixels at 300 dpi
MARK_LENGTH = round(4 * MM)
MARK_GAP = round(1.5 * MM)
MARK_WIDTH = 2
JPEG_QUALITY = 92


def paper_mm(paper: str) -> tuple[float, float]:
    w, h = PAPERS[paper]
    return round(w / MM, 1), round(h / MM, 1)


def _blank_card(title: str) -> Image.Image:
    """A plain card with the title, for a card that has no picture."""
    card = Image.new("RGB", (CARD_W, CARD_H), (242, 238, 228))
    draw = ImageDraw.Draw(card)
    draw.rectangle((0, 0, CARD_W - 1, CARD_H - 1), outline=(150, 150, 150), width=3)
    font = _font(44)
    lines = _wrap(draw, " ".join((title or "Card").split()), font, CARD_W - 100, 8)
    height = len(lines) * 56
    y = (CARD_H - height) // 2
    for line in lines:
        draw.text(((CARD_W - draw.textlength(line, font=font)) / 2, y), line, fill=(40, 40, 40), font=font)
        y += 56
    return card


def card_image(art: Path | None, title: str) -> Image.Image:
    """The card's picture scaled to fill the card shape (cropped at the edges), or a plain titled card."""
    if art is not None:
        try:
            with Image.open(art) as src:
                src = ImageOps.exif_transpose(src)
                return ImageOps.fit(src.convert("RGB"), (CARD_W, CARD_H), Image.LANCZOS, centering=(0.5, 0.35))
        except (OSError, ValueError, Image.DecompressionBombError):
            pass
    return _blank_card(title)


def _marks(draw: ImageDraw.ImageDraw, left: int, top: int) -> None:
    right, bottom = left + COLUMNS * CARD_W, top + ROWS * CARD_H
    ink = (0, 0, 0)
    for col in range(COLUMNS + 1):
        x = left + col * CARD_W
        draw.line((x, top - MARK_GAP - MARK_LENGTH, x, top - MARK_GAP), fill=ink, width=MARK_WIDTH)
        draw.line((x, bottom + MARK_GAP, x, bottom + MARK_GAP + MARK_LENGTH), fill=ink, width=MARK_WIDTH)
    for row in range(ROWS + 1):
        y = top + row * CARD_H
        draw.line((left - MARK_GAP - MARK_LENGTH, y, left - MARK_GAP, y), fill=ink, width=MARK_WIDTH)
        draw.line((right + MARK_GAP, y, right + MARK_GAP + MARK_LENGTH, y), fill=ink, width=MARK_WIDTH)


def grid_origin(paper: str) -> tuple[int, int]:
    """Pixel position of the top left corner of the card grid on the page (the grid is centred)."""
    width, height = PAPERS[paper]
    return (width - COLUMNS * CARD_W) // 2, (height - ROWS * CARD_H) // 2


def compose_page(cards: list[tuple[Path | None, str]], paper: str, crop_marks: bool) -> Image.Image:
    """One page (at most nine cards) as a 300 dpi RGB picture."""
    sheet = Image.new("RGB", PAPERS[paper], (255, 255, 255))
    left, top = grid_origin(paper)
    for n, (art, title) in enumerate(cards[:PER_PAGE]):
        row, col = divmod(n, COLUMNS)
        sheet.paste(card_image(art, title), (left + col * CARD_W, top + row * CARD_H))
    if crop_marks:
        _marks(ImageDraw.Draw(sheet), left, top)
    return sheet


def build_pdf(cards: list[tuple[Path | None, str]], paper: str = "letter", crop_marks: bool = True) -> tuple[bytes, int]:
    """(PDF bytes, page count) for cards given as (picture file or None, title), nine to a page in order."""
    if paper not in PAPERS:
        raise ValueError("Unknown paper")
    if not cards:
        raise ValueError("No cards")
    pages: list[Image.Image] = []
    for start in range(0, len(cards), PER_PAGE):
        sheet = compose_page(cards[start : start + PER_PAGE], paper, crop_marks)
        out = io.BytesIO()
        sheet.save(out, "JPEG", quality=JPEG_QUALITY, subsampling=0, dpi=(DPI, DPI))
        sheet.close()
        # Reopened from its bytes so the PDF writer copies the JPEG as it is, and only the compressed pages stay in memory.
        pages.append(Image.open(io.BytesIO(out.getvalue())))
    pdf = io.BytesIO()
    pages[0].save(pdf, "PDF", resolution=DPI, save_all=True, append_images=pages[1:], title="Lantern cards")
    return pdf.getvalue(), len(pages)
