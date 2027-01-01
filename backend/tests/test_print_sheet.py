"""The printable card sheet (PDF): page count and size, cover fit, limits, admin only.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_print_sheet.py
"""
import io
import os
import re

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import archives, db, print_sheet, ratelimit, routes_print_sheet
from backend.db import get_db, hash_secret
from backend.tests.test_abs_cards import A, ROOT


def media_boxes(pdf: bytes) -> list[tuple[float, float]]:
    return [(float(m[2]), float(m[3])) for m in re.findall(rb"/MediaBox\s*\[\s*(\S+)\s+(\S+)\s+(\S+)\s+(\S+)\s*\]", pdf) for m in [[x.decode() for x in m]]]


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    ratelimit._attempts.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, name, role, admin in (("root", "root", "admin", 1), ("pa", "parentA", "parent", 0)):
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
                (uid, name, hash_secret("pw"), role, admin),
            )
        conn.execute("INSERT INTO households (id, name, owner_id, created_at, auto_new_cards) VALUES ('hA', 'hA', 'pa', 0, 1)")
        conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hA', 'pa', 'owner', 0)")
        conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hA', 'root', 'parent', 0)")
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")
    art = tmp_path / "wide.png"
    Image.new("RGB", (1200, 600), (200, 20, 20)).save(art)  # not card-shaped: must be cropped to fill
    cards = [{"slug": f"card-{n}", "title": f"Card {n}", "coverUrl": "/art/wide" if n % 2 == 0 else None} for n in range(12)]
    monkeypatch.setattr(archives, "build_library", lambda: cards)
    monkeypatch.setattr(routes_print_sheet, "_cover_path", lambda url: art if url == "/art/wide" else None)
    app = FastAPI()
    app.include_router(routes_print_sheet.router)
    with TestClient(app) as c:
        yield c


def post(client, slugs, headers=None, **extra):
    return client.post("/api/admin/print-sheet", json={"slugs": slugs, **extra}, headers=ROOT() if headers is None else headers)


def test_admin_only(client):
    assert post(client, ["card-0"], headers=A()).status_code == 403
    assert post(client, ["card-0"], headers={}).status_code in (401, 403)


def test_card_pixel_size_is_cr80():
    assert (print_sheet.CARD_W, print_sheet.CARD_H) == (638, 1011)
    assert abs(print_sheet.CARD_W / print_sheet.MM - 54) < 0.1 and abs(print_sheet.CARD_H / print_sheet.MM - 85.6) < 0.05
    for paper in ("letter", "a4"):  # nine cards fit with room for crop marks
        w, h = print_sheet.PAPERS[paper]
        assert 3 * print_sheet.CARD_W + 2 * (print_sheet.MARK_GAP + print_sheet.MARK_LENGTH) < w
        assert 3 * print_sheet.CARD_H + 2 * (print_sheet.MARK_GAP + print_sheet.MARK_LENGTH) < h


@pytest.mark.parametrize("paper,size", [("letter", (612.0, 792.0)), ("a4", (595.2, 842.0))])
def test_pdf_pages_and_size(client, paper, size):
    r = post(client, [f"card-{n}" for n in range(10)], paper=paper)
    assert r.status_code == 200, r.text
    assert r.headers["content-type"] == "application/pdf" and r.content.startswith(b"%PDF")
    assert r.headers["x-page-count"] == "2"
    boxes = media_boxes(r.content)
    assert len(boxes) == 2
    for w, h in boxes:
        assert abs(w - size[0]) < 0.6 and abs(h - size[1]) < 0.6  # exact physical size: A4 is 595.28 x 841.89 pt
    assert len(re.findall(rb"/Type\s*/Page\b", r.content)) == 2


def test_nine_cards_one_page_and_duplicates(client):
    assert post(client, [f"card-{n}" for n in range(9)]).headers["x-page-count"] == "1"
    assert post(client, ["card-1"] * 9 + ["card-2"]).headers["x-page-count"] == "2"


def test_limits_and_unknown_slugs(client):
    assert post(client, []).status_code == 422
    assert post(client, ["card-0"] * 91).status_code == 422
    assert post(client, ["card-0"] * 90).status_code == 200  # ten pages, the most allowed
    missing = post(client, ["card-0", "nope"])
    assert missing.status_code == 404 and "nope" in missing.json()["detail"]
    assert post(client, ["card-0"], paper="legal").status_code == 422


def test_page_layout_pixels(tmp_path):
    art = tmp_path / "wide.png"
    Image.new("RGB", (1200, 600), (200, 20, 20)).save(art)
    fitted = print_sheet.card_image(art, "t")
    assert fitted.size == (638, 1011) and fitted.getpixel((5, 5)) == (200, 20, 20) and fitted.getpixel((632, 1005)) == (200, 20, 20)
    for paper in ("letter", "a4"):
        w, h = print_sheet.PAPERS[paper]
        left, top = print_sheet.grid_origin(paper)
        assert abs(left - (w - 3 * 638 - left)) <= 1 and abs(top - (h - 3 * 1011 - top)) <= 1  # centred
        marked = print_sheet.compose_page([(art, "t")] * 9, paper, True)
        plain = print_sheet.compose_page([(art, "t")] * 9, paper, False)
        assert marked.getpixel((left + 10, top + 10)) == (200, 20, 20)  # the first card
        assert marked.getpixel((left + 3 * 638 - 10, top + 3 * 1011 - 10)) == (200, 20, 20)  # the ninth
        assert marked.getpixel((10, 10)) == (255, 255, 255)
        mark_y = top - print_sheet.MARK_GAP - 10  # above the first vertical cut line
        assert marked.getpixel((left + 638, mark_y)) == (0, 0, 0) and plain.getpixel((left + 638, mark_y)) == (255, 255, 255)
        # Marks never touch a card: the grid is identical with and without them.
        assert marked.crop((left, top, left + 3 * 638, top + 3 * 1011)).tobytes() == plain.crop((left, top, left + 3 * 638, top + 3 * 1011)).tobytes()


def test_card_without_picture_shows_title():
    blank = print_sheet.card_image(None, "The Little Fox")
    assert blank.size == (638, 1011)
    assert len({blank.getpixel((x, 500)) for x in range(100, 540)}) > 1  # text pixels in the middle row band
