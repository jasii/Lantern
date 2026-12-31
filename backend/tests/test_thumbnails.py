"""Scaled-down cover thumbnails stored in DATA_DIR/metadata/thumbnails while full-res art stays intact."""
import io
import os
from pathlib import Path

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import (
    abs_card_files,
    abs_cards,
    abs_export,
    archives,
    collection_store,
    db,
    routes_abs,
    routes_abs_cards,
    routes_abs_sources,
    routes_card_details,
    routes_collections,
    routes_library,
    routes_thumbnails,
    thumbnails,
)
from backend.db import get_db
from backend.tests.test_abs_cards import A, B, ROOT, STATE, env, library, make, png  # noqa: F401


@pytest.fixture()
def client(env):
    app = FastAPI()
    for r in (
        routes_abs_cards.router,
        routes_abs_sources.router,
        routes_library.router,
        routes_abs.router,
        routes_card_details.router,
        routes_collections.router,
        routes_thumbnails.router,
    ):
        app.include_router(r)
    with TestClient(app) as c:
        c.cache = env.cache
        yield c


def _hi_res_png(size=(788, 1248), color=(40, 120, 200)) -> bytes:
    out = io.BytesIO()
    Image.new("RGB", size, color).save(out, "PNG")
    return out.getvalue()


def test_abs_card_thumbnail_stored_in_metadata_while_original_stays_hi_res(client, tmp_path):
    STATE["cover"] = _hi_res_png((788, 1248))
    slug = make(client)["slug"]

    lib = client.get("/api/library", headers=A()).json()
    card = next(c for c in lib["cards"] if c["slug"] == slug)
    assert card["coverUrl"].startswith(f"/cache/{slug}/")
    assert card["thumbUrl"].startswith(f"/api/thumbnails/cards/{slug}?v=")

    # Thumbnail is already created in DATA_DIR/metadata/thumbnails at 360x570 WebP.
    thumb_files = list((tmp_path / "metadata" / "thumbnails").glob(f"card-{slug}-*.webp"))
    assert len(thumb_files) == 1
    with Image.open(thumb_files[0]) as th:
        assert th.format == "WEBP"
        assert th.size == (thumbnails.THUMB_WIDTH, thumbnails.THUMB_HEIGHT)

    # Serving thumbnail returns immutable WebP; another household gets 404.
    r = client.get(card["thumbUrl"], headers=A())
    assert r.status_code == 200
    assert r.headers["content-type"] == "image/webp"
    assert "immutable" in r.headers["cache-control"]
    assert client.get(card["thumbUrl"], headers=B()).status_code == 404

    # Full-res cover in /cache and card export stay at full card size (638x1011), not shrunk to thumbnail size (360x570).
    full = client.get(card["coverUrl"], headers=A())
    assert full.status_code == 200
    with Image.open(io.BytesIO(full.content)) as im:
        assert im.size == (638, 1011)

    with get_db() as conn:
        row = abs_cards.get_row(conn, slug)
    exported_png = abs_export._png_cover(slug, row["cover_path"])
    assert exported_png is not None
    with Image.open(io.BytesIO(exported_png)) as im:
        assert im.size == (638, 1011)

    built = abs_card_files.build(card)
    assert built["manifest"]["files"]["images/cover_image.jpg"]["bytes"] == len(full.content)


def test_custom_art_replaces_stale_thumbnail(client, tmp_path):
    slug = make(client)["slug"]
    before_thumb = client.get(f"/api/cards/{slug}", headers=A()).json()["card"]["thumbUrl"]
    before_files = list((tmp_path / "metadata" / "thumbnails").glob(f"card-{slug}-*.webp"))
    assert len(before_files) == 1

    up = client.put(
        f"/api/admin/cards/{slug}/art",
        headers=ROOT(),
        files={"file": ("art.png", _hi_res_png((788, 1248), color=(220, 40, 40)), "image/png")},
    )
    assert up.status_code == 200
    after_card = up.json()["card"]
    assert after_card["thumbUrl"] != before_thumb

    after_files = list((tmp_path / "metadata" / "thumbnails").glob(f"card-{slug}-*.webp"))
    assert len(after_files) == 1
    assert after_files[0] != before_files[0]

    # Full-resolution upload and .7z cover export stay 788x1248 (>300 DPI).
    full = client.get(after_card["coverUrl"], headers=A())
    assert full.status_code == 200
    with Image.open(io.BytesIO(full.content)) as im:
        assert im.size == (788, 1248)
    with get_db() as conn:
        row = abs_cards.get_row(conn, slug)
    exported_png = abs_export._png_cover(slug, row["cover_path"])
    assert exported_png is not None
    with Image.open(io.BytesIO(exported_png)) as im:
        assert im.size == (788, 1248)


def test_collection_custom_art_thumbnail_and_reset(client, tmp_path):
    slug = make(client)["slug"]
    created = client.post("/api/admin/collections", headers=ROOT(), json={"name": "Bedtime", "slugs": [slug]}).json()
    key = created["key"]

    up = client.put(
        f"/api/admin/collections/{key}/art",
        headers=ROOT(),
        files={"file": ("col.png", _hi_res_png((788, 1248), color=(30, 180, 90)), "image/png")},
    )
    assert up.status_code == 200
    body = up.json()
    assert body["thumbUrl"].startswith(f"/api/thumbnails/collections/{key}?v=")

    lib = client.get("/api/library", headers=A()).json()
    assert lib["collectionThumbCovers"]["Bedtime"] == body["thumbUrl"]

    r = client.get(body["thumbUrl"], headers=A())
    assert r.status_code == 200 and r.headers["content-type"] == "image/webp"
    assert len(list((tmp_path / "metadata" / "thumbnails").glob(f"col-{key}-*.webp"))) == 1

    # Resetting collection art removes its custom thumbnail and falls back to the first book's thumbnail.
    reset = client.delete(f"/api/admin/collections/{key}/art", headers=ROOT()).json()
    assert reset["customArt"] is False
    cols = client.get("/api/admin/collections", headers=ROOT()).json()["collections"]
    col = next(c for c in cols if c["key"] == key)
    assert col["thumbUrl"].startswith(f"/api/thumbnails/cards/{slug}?v=")
    assert list((tmp_path / "metadata" / "thumbnails").glob(f"col-{key}-*.webp")) == []


def test_collection_thumbnail_follows_sharing_and_is_private(client):
    slug = make(client)["slug"]
    key = client.post("/api/admin/collections", headers=ROOT(), json={"name": "Bedtime", "slugs": [slug]}).json()["key"]
    up = client.put(
        f"/api/admin/collections/{key}/art",
        headers=ROOT(),
        files={"file": ("col.png", _hi_res_png((788, 1248), color=(30, 180, 90)), "image/png")},
    )
    url = up.json()["thumbUrl"]

    ok = client.get(url, headers=A())
    assert ok.status_code == 200
    # Behind sign-in: a shared cache must not keep it for anyone else.
    assert ok.headers["cache-control"].startswith("private")
    assert "public" not in ok.headers["cache-control"]
    assert client.get(f"/api/collection-art/{up.json()['coverUrl'].rsplit('/', 1)[-1]}", headers=A()).headers["cache-control"].startswith("private")
    # Another household has none of the books, so the collection does not exist for it.
    assert client.get(url, headers=B()).status_code == 404
    # The server admin sees it (the admin collections list shows it).
    assert client.get(url, headers=ROOT()).status_code == 200

    # A hidden collection stays out of the library, but the admin list still shows its picture.
    with get_db() as conn:
        conn.execute("UPDATE collections SET hidden = 1 WHERE id = ?", (int(key),))
    assert client.get(url, headers=A()).status_code == 404
    assert client.get(url, headers=ROOT()).status_code == 200


def test_collection_pictures_and_names_stay_in_the_families_that_see_them(client):
    slug = make(client)["slug"]
    key = client.post("/api/admin/collections", headers=ROOT(), json={"name": "Bedtime", "slugs": [slug]}).json()["key"]
    full = client.put(
        f"/api/admin/collections/{key}/art", headers=ROOT(), files={"file": ("col.png", _hi_res_png(), "image/png")}
    ).json()["coverUrl"]

    mine = client.get("/api/library", headers=A()).json()
    assert mine["collectionCovers"] == {"Bedtime": full} and "Bedtime" in mine["collectionThumbCovers"]
    assert client.get(full, headers=A()).status_code == 200

    # The other family has none of the books: no name, no address, and the exact address does not open.
    other = client.get("/api/library", headers=B()).json()
    assert other["collectionCovers"] == {} and other["collectionThumbCovers"] == {}
    assert client.get(full, headers=B()).status_code == 404

    with get_db() as conn:
        conn.execute("UPDATE collections SET hidden = 1 WHERE id = ?", (int(key),))
    assert client.get(full, headers=A()).status_code == 404
    assert client.get(full, headers=ROOT()).status_code == 200
