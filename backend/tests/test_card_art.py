"""Custom card and collection art, the track icon library and per-track icons for Audiobookshelf cards.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_card_art.py
"""
import io
import itertools
import json
import os
import subprocess

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import archives, artwork, card_overrides, icon_store, image_gen, routes_card_details, routes_collections, routes_icons
from backend.db import get_db
from backend.tests.test_abs_cards import A, B, ROOT, STATE, env, library, make, png, px  # noqa: F401  (env is a fixture)


@pytest.fixture()
def client(env):
    app = FastAPI()
    for r in (routes_card_details.router, routes_collections.router, routes_icons.router):
        app.include_router(r)
    # `env` has the library and Audiobookshelf routes; this one adds the rest on the same database and cache.
    from backend import routes_abs, routes_abs_cards, routes_abs_sources, routes_library

    for r in (routes_abs_cards.router, routes_abs_sources.router, routes_library.router, routes_abs.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.cache = env.cache
        c.seen = env.seen
        yield c


def jpeg(size=(200, 300), color=(10, 200, 30)):
    out = io.BytesIO()
    Image.new("RGB", size, color).save(out, "JPEG")
    return out.getvalue()


def webp(size=(200, 300)):
    out = io.BytesIO()
    Image.new("RGB", size, (1, 2, 3)).save(out, "WEBP")
    return out.getvalue()


def up(data, name="x.png", kind="image/png"):
    return {"file": (name, data, kind)}


def card_of(client, slug):
    return next(c for c in library(client, ROOT()) if c["slug"] == slug)


# --- upload validation ----------------------------------------------------------------------------------------


def test_validation_accepts_png_jpeg_webp_and_strips_metadata():
    for data in (png((50, 80)), jpeg(), webp()):
        assert artwork.open_upload(data).size
        art = artwork.compose_upload_art(data)
        assert Image.open(io.BytesIO(art)).size == artwork.CARD_SIZE
    # Metadata (EXIF) is dropped when the picture is re-encoded.
    img = Image.new("RGB", (20, 20), (9, 9, 9))
    exif = Image.Exif()
    exif[0x010E] = "secret description"
    buf = io.BytesIO()
    img.save(buf, "JPEG", exif=exif)
    assert b"secret description" in buf.getvalue()
    assert b"secret description" not in artwork.compose_upload_art(buf.getvalue())
    assert b"secret description" not in artwork.clean_upload(buf.getvalue())


def test_validation_refuses_svg_other_formats_garbage_and_big_files(monkeypatch):
    svg = b'<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"><script>alert(1)</script></svg>'
    gif = io.BytesIO()
    Image.new("RGB", (10, 10)).save(gif, "GIF")
    for bad in (svg, gif.getvalue(), b"not a picture", b""):
        with pytest.raises(artwork.UploadError) as err:
            artwork.open_upload(bad)
        assert err.value.status == 422
    with pytest.raises(artwork.UploadError) as err:
        artwork.open_upload(b"0" * (artwork.MAX_UPLOAD_BYTES + 1))
    assert err.value.status == 413
    monkeypatch.setattr(artwork, "MAX_PIXELS", 100)
    with pytest.raises(artwork.UploadError):
        artwork.open_upload(png((20, 20)))


def test_chunked_oversize_body_is_refused_before_parsing(client, monkeypatch):
    slug = make(client)["slug"]
    url = f"/api/admin/cards/{slug}/art"
    size = artwork.MAX_UPLOAD_BYTES + artwork.FORM_OVERHEAD_BYTES + 1
    boundary = "xBOUNDARYx"
    head = f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="a.png"\r\nContent-Type: image/png\r\n\r\n'.encode()

    def body():  # a generator makes the client send it chunked, with no Content-Length
        yield head
        for _ in range(size // 65536 + 1):
            yield b"0" * 65536
        yield f"\r\n--{boundary}--\r\n".encode()

    from starlette.requests import Request

    async def no_parse(self, *a, **k):  # the cap must trip before the form parser sees the body
        raise AssertionError("form was parsed")

    monkeypatch.setattr(Request, "form", no_parse)
    r = client.put(url, content=body(), headers={**ROOT(), "Content-Type": f"multipart/form-data; boundary={boundary}"})
    assert r.status_code == 413


def test_routes_refuse_bad_uploads(client):
    slug = make(client)["slug"]
    url = f"/api/admin/cards/{slug}/art"
    svg = b'<svg xmlns="http://www.w3.org/2000/svg"/>'
    assert client.put(url, files=up(svg, "a.svg", "image/svg+xml"), headers=ROOT()).status_code == 422
    # The name and content type don't matter: the bytes decide.
    assert client.put(url, files=up(svg, "a.png", "image/png"), headers=ROOT()).status_code == 422
    assert client.put(url, files=up(b"junk"), headers=ROOT()).status_code == 422
    assert client.put(url, files=up(b"0" * (artwork.MAX_UPLOAD_BYTES + 1)), headers=ROOT()).status_code == 413
    assert client.put(url, headers=ROOT()).status_code == 422  # no file


# --- card art ---------------------------------------------------------------------------------------------------


def test_upload_keeps_its_resolution_up_to_a_limit():
    # A big card-shaped picture keeps its size; a big landscape one keeps its width; a huge one is capped.
    assert Image.open(io.BytesIO(artwork.compose_upload_art(png((1276, 2022))))).size == (1276, 2022)
    assert Image.open(io.BytesIO(artwork.compose_upload_art(png((1024, 1536))))).size == (969, 1536)
    assert Image.open(io.BytesIO(artwork.compose_upload_art(png((1914, 1000))))).size == (1914, 3033)
    cap = (artwork.CARD_SIZE[0] * artwork.UPLOAD_MAX_SCALE, artwork.CARD_SIZE[1] * artwork.UPLOAD_MAX_SCALE)
    assert Image.open(io.BytesIO(artwork.compose_upload_art(png((4000, 6000))))).size == cap
    # Automatic covers stay CARD_SIZE.
    assert Image.open(io.BytesIO(artwork.compose_card_art(png((1276, 2022))))).size == artwork.CARD_SIZE


def test_set_art_reset_and_refresh_survival(client):
    slug = make(client)["slug"]
    auto = card_of(client, slug)["coverUrl"]
    r = client.put(f"/api/admin/cards/{slug}/art", files=up(png((300, 300), left=(0, 255, 0), right=(0, 255, 0))), headers=ROOT())
    assert r.status_code == 200, r.text
    custom = r.json()["card"]["coverUrl"]
    assert custom != auto and custom.startswith(f"/cache/{slug}/")
    assert not (client.cache / slug / auto.split("/")[-1]).exists()
    served = client.get(custom, headers=A()).content
    assert Image.open(io.BytesIO(served)).size == artwork.CARD_SIZE and px(served, (300, 500))[1] > 200
    # Refreshing from Audiobookshelf keeps the picture chosen by hand.
    STATE["cover"] = png((300, 300), left=(255, 0, 0), right=(255, 0, 0))
    assert client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert card_of(client, slug)["coverUrl"] == custom
    # Reset: the automatic picture comes back (from the server's current cover).
    r = client.delete(f"/api/admin/cards/{slug}/art", headers=ROOT())
    assert r.status_code == 200
    back = r.json()["card"]["coverUrl"]
    assert back != custom and not (client.cache / slug / custom.split("/")[-1]).exists()
    assert px(client.get(back, headers=A()).content, (300, 500))[0] > 200
    # And the next refresh updates it again.
    STATE["cover"] = png((300, 300), left=(0, 0, 255), right=(0, 0, 255))
    client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT())
    assert px(client.get(card_of(client, slug)["coverUrl"], headers=A()).content, (300, 500))[2] > 200


def test_reset_art_without_a_cover_leaves_no_picture(client):
    slug = make(client, item="li_nocover")["slug"]
    assert card_of(client, slug)["coverUrl"] is None
    client.put(f"/api/admin/cards/{slug}/art", files=up(jpeg()), headers=ROOT())
    assert card_of(client, slug)["coverUrl"]
    assert client.delete(f"/api/admin/cards/{slug}/art", headers=ROOT()).json()["card"]["coverUrl"] is None
    assert list((client.cache / slug).glob("cover-*")) == []


def test_art_is_for_audiobookshelf_cards_admin_only(client, monkeypatch):
    slug = make(client)["slug"]
    for headers in (A(), B()):
        assert client.put(f"/api/admin/cards/{slug}/art", files=up(png((50, 50))), headers=headers).status_code == 403
        assert client.delete(f"/api/admin/cards/{slug}/art", headers=headers).status_code == 403
    assert client.put("/api/admin/cards/abs-nope/art", files=up(png((50, 50))), headers=ROOT()).status_code == 404
    assert client.delete("/api/admin/cards/abs-nope/art", headers=ROOT()).status_code == 404


def archive_card(monkeypatch, slug="up"):
    monkeypatch.setattr(archives, "index_single_archive", lambda p: {"slug": p.stem, "archiveName": p.name, "card": {"Title": "U"}, "tracks": [], "coverUrl": f"/cache/{p.stem}/cover.png", "downloadUrl": ""})
    (archives.ARCHIVES_DIR).mkdir(exist_ok=True)
    (archives.ARCHIVES_DIR / f"{slug}.7z").write_bytes(b"7z")
    with get_db() as conn:
        conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hA', ?, 0)", (slug,))


def test_archive_card_art_set_reset_and_version(client, monkeypatch):
    from backend import offline

    archive_card(monkeypatch)
    plain = offline.manifest_card(card_of(client, "up"))
    assert plain["coverUrl"] == "/cache/up/cover.png"
    r = client.put("/api/admin/cards/up/art", files=up(png((300, 300), left=(0, 255, 0), right=(0, 255, 0))), headers=ROOT())
    assert r.status_code == 200, r.text
    url = r.json()["card"]["coverUrl"]
    assert url.startswith("/api/card-art/up-") and url.endswith(".jpg")
    assert card_of(client, "up")["coverUrl"] == url
    served = client.get(url, headers=A())
    assert served.status_code == 200 and Image.open(io.BytesIO(served.content)).size == artwork.CARD_SIZE
    assert client.get(url).status_code in (401, 403)
    # Shown in the library list and the offline manifest, which re-syncs.
    listed = next(c for c in client.get("/api/library", headers=A()).json()["cards"] if c["slug"] == "up")
    assert listed["coverUrl"] == url
    custom = offline.manifest_card(card_of(client, "up"))
    assert custom["coverUrl"] == url and custom["version"] != plain["version"]
    # A detail edit keeps the picture, and a new picture replaces the old file.
    client.patch("/api/admin/cards/up", json={"title": "New"}, headers=ROOT())
    assert card_of(client, "up")["coverUrl"] == url
    client.patch("/api/admin/cards/up", json={"title": ""}, headers=ROOT())
    url2 = client.put("/api/admin/cards/up/art", files=up(jpeg()), headers=ROOT()).json()["card"]["coverUrl"]
    assert url2 != url and client.get(url, headers=A()).status_code == 404
    # Reset: the archive's own cover is back and the file is gone.
    r = client.delete("/api/admin/cards/up/art", headers=ROOT())
    assert r.status_code == 200 and r.json()["card"]["coverUrl"] == "/cache/up/cover.png"
    assert client.get(url2, headers=A()).status_code == 404
    assert offline.manifest_card(card_of(client, "up"))["version"] == plain["version"]
    assert client.delete("/api/admin/cards/up/art", headers=ROOT()).status_code == 200  # nothing to reset is fine
    assert client.put("/api/admin/cards/nope/art", files=up(jpeg()), headers=ROOT()).status_code == 404


def test_archive_art_is_served_by_item_cover_and_only_to_who_can_see_the_card(client, monkeypatch):
    archive_card(monkeypatch)
    url = client.put("/api/admin/cards/up/art", files=up(png((300, 300), left=(0, 255, 0), right=(0, 255, 0))), headers=ROOT()).json()["card"]["coverUrl"]
    cover = client.get("/api/items/up/cover", headers=A())
    assert cover.status_code == 200 and cover.headers["content-type"].startswith("image/jpeg")
    assert Image.open(io.BytesIO(cover.content)).size == artwork.CARD_SIZE
    assert client.get(url, headers=A()).status_code == 200
    # Household B has no share of this card: it can't fetch the picture by name.
    assert client.get(url, headers=B()).status_code == 404
    with get_db() as conn:
        conn.execute("DELETE FROM household_card_shares WHERE card_slug = 'up'")
    assert client.get(url, headers=A()).status_code == 404


def test_archive_card_art_admin_only(client, monkeypatch):
    archive_card(monkeypatch)
    for headers in (A(), B()):
        assert client.put("/api/admin/cards/up/art", files=up(png((50, 50))), headers=headers).status_code == 403
        assert client.delete("/api/admin/cards/up/art", headers=headers).status_code == 403
    assert card_of(client, "up")["coverUrl"] == "/cache/up/cover.png"


# --- collection art ---------------------------------------------------------------------------------------------


def test_collection_art_set_reset_and_delete(client):
    slug = make(client)["slug"]
    key = client.post("/api/admin/collections", json={"name": "Space", "slugs": [slug]}, headers=ROOT()).json()["key"]
    listed = lambda: next(c for c in client.get("/api/admin/collections", headers=ROOT()).json()["collections"] if c["key"] == key)  # noqa: E731
    first_cover = card_of(client, slug)["coverUrl"]
    assert listed()["coverUrl"] == first_cover and listed()["customArt"] is False
    assert client.get("/api/library", headers=A()).json()["collectionCovers"] == {}

    r = client.put(f"/api/admin/collections/{key}/art", files=up(jpeg()), headers=ROOT())
    assert r.status_code == 200, r.text
    url = r.json()["coverUrl"]
    assert url.startswith("/api/collection-art/") and listed()["coverUrl"] == url and listed()["customArt"] is True
    assert Image.open(io.BytesIO(client.get(url, headers=A()).content)).size == artwork.CARD_SIZE
    assert client.get(url).status_code in (401, 403)
    assert "immutable" in client.get(url, headers=A()).headers["cache-control"]
    # The library tells every client which collections have a picture.
    assert client.get("/api/library", headers=A()).json()["collectionCovers"] == {"Space": url}
    # Replacing it removes the old file.
    url2 = client.put(f"/api/admin/collections/{key}/art", files=up(png((90, 90))), headers=ROOT()).json()["coverUrl"]
    assert url2 != url and client.get(url, headers=A()).status_code == 404

    assert client.put(f"/api/admin/collections/{key}/art", files=up(b"<svg/>"), headers=ROOT()).status_code == 422
    assert client.put(f"/api/admin/collections/{key}/art", files=up(jpeg()), headers=A()).status_code == 403
    assert client.delete(f"/api/admin/collections/{key}/art", headers=A()).status_code == 403
    assert client.put("/api/admin/collections/999/art", files=up(jpeg()), headers=ROOT()).status_code == 404

    r = client.delete(f"/api/admin/collections/{key}/art", headers=ROOT())
    assert r.json() == {"key": key, "coverUrl": first_cover, "customArt": False}
    assert client.get(url2, headers=A()).status_code == 404 and listed()["customArt"] is False

    # Deleting a collection removes its picture.
    url3 = client.put(f"/api/admin/collections/{key}/art", files=up(jpeg()), headers=ROOT()).json()["coverUrl"]
    folder = icon_store.dbmod.DATA_DIR / "collection_art"
    assert len(list(folder.iterdir())) == 1
    assert client.delete(f"/api/admin/collections/{key}", headers=ROOT()).status_code == 200
    assert list(folder.iterdir()) == [] and client.get(url3, headers=A()).status_code == 404


def test_automatic_collection_art_is_stored_and_restored(client):
    make(client, item="li_a", title="Saga: One")
    make(client, item="li_b", title="Saga: Two")
    cols = client.get("/api/admin/collections", headers=ROOT()).json()["collections"]
    auto = next(c for c in cols if c["key"].startswith("auto:"))  # two titles with a shared start make "Saga"
    r = client.put(f"/api/admin/collections/{auto['key']}/art", files=up(jpeg()), headers=ROOT())
    assert r.status_code == 200 and not r.json()["key"].startswith("auto:")
    assert client.get("/api/library", headers=A()).json()["collectionCovers"][auto["name"]] == r.json()["coverUrl"]
    # Restoring the automatic collection drops its stored row and its picture.
    assert client.post(f"/api/admin/collections/{r.json()['key']}/restore", headers=ROOT()).status_code == 200
    assert list((icon_store.dbmod.DATA_DIR / "collection_art").iterdir()) == []


# --- the icon library -------------------------------------------------------------------------------------------


def icon_png(color, size=(16, 16)):
    out = io.BytesIO()
    Image.new("RGBA", size, color).save(out, "PNG")
    return out.getvalue()


def make_uploaded(client, monkeypatch, cards):
    """cards: {slug: [(track title, icon bytes or None), ...]}. Fake archives whose icons sit in the cache like indexed ones."""
    archives.ARCHIVES_DIR.mkdir(exist_ok=True)
    data = {}
    for name, tracks in cards.items():
        slug = archives.slug_for_archive(f"{name}.7z")  # the cache folder is named like this
        (archives.ARCHIVES_DIR / f"{name}.7z").write_bytes(b"7z" + name.encode())
        images = client.cache / slug / "files" / "Root" / "images"
        images.mkdir(parents=True, exist_ok=True)
        rows = []
        for n, (title, icon) in enumerate(tracks, start=1):
            url = None
            if icon is not None:
                (images / f"{n}.png").write_bytes(icon)
                url = f"/cache/{slug}/files/Root/images/{n}.png"
            rows.append({"num": n, "title": title, "duration": 1, "iconUrl": url, "audioUrl": f"/api/audio/{slug}/{n}"})
        data[f"{name}.7z"] = {"slug": slug, "archiveName": f"{name}.7z", "archiveSize": 3, "card": {"Title": name}, "tracks": rows, "coverUrl": None, "downloadUrl": ""}
    monkeypatch.setattr(archives, "index_single_archive", lambda p: data[p.name])


def test_icon_library_dedupes_searches_and_pages(client, monkeypatch):
    red, blue, green = icon_png((255, 0, 0, 255)), icon_png((0, 0, 255, 255)), icon_png((0, 255, 0, 255))
    make_uploaded(client, monkeypatch, {
        "one": [("The Red Hen", red), ("Blue Whale", blue), ("No icon", None)],
        "two": [("Red Hen Again", red), ("Big cover", icon_png((1, 2, 3, 255), (200, 200))), ("Green Frog", green)],
    })
    r = client.get("/api/admin/icons", headers=ROOT())
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["total"] == 3  # red once, the 200px picture is not an icon
    top = body["items"][0]  # most used first
    assert top["count"] == 2 and top["titles"] == ["The Red Hen", "Red Hen Again"]
    assert top["url"] == f"/api/icons/{top['id']}.png" and len(top["id"]) == 32
    served = client.get(top["url"], headers=A())
    assert served.status_code == 200 and served.content == red and served.headers["content-type"] == "image/png"
    assert "immutable" in served.headers["cache-control"]
    assert client.get(top["url"]).status_code in (401, 403)

    assert [i["titles"][0] for i in client.get("/api/admin/icons?q=whale", headers=ROOT()).json()["items"]] == ["Blue Whale"]
    assert client.get("/api/admin/icons?q=red%20hen", headers=ROOT()).json()["total"] == 1
    assert client.get("/api/admin/icons?q=zebra", headers=ROOT()).json() == {"items": [], "total": 0}
    p1 = client.get("/api/admin/icons?page_size=2&page=1", headers=ROOT()).json()
    p2 = client.get("/api/admin/icons?page_size=2&page=2", headers=ROOT()).json()
    assert p1["total"] == p2["total"] == 3 and len(p1["items"]) == 2 and len(p2["items"]) == 1
    assert {i["id"] for i in p1["items"]}.isdisjoint(i["id"] for i in p2["items"])
    assert client.get("/api/admin/icons", headers=A()).status_code == 403
    assert client.get("/api/admin/icons?page=0", headers=ROOT()).status_code == 422
    assert client.get("/api/icons/nothing.png", headers=A()).status_code == 404

    # A new archive changes the library: the index is rebuilt.
    make_uploaded(client, monkeypatch, {"one": [("The Red Hen", red)], "three": [("Yellow Duck", icon_png((255, 255, 0, 255)))]})
    assert client.get("/api/admin/icons", headers=ROOT()).json()["total"] == 2


def test_icon_library_from_a_real_archive(client, tmp_path):
    """The icons come out of a real .7z through the normal indexer."""
    import shutil

    if not shutil.which("bsdtar"):
        pytest.skip("bsdtar not installed")
    root = tmp_path / "build" / "Story"
    (root / "images").mkdir(parents=True)
    (root / "audio_files").mkdir()
    (root / "card.txt").write_text("Title:: Story\nCardID:: ZZZZZ\n")
    (root / "tracks.txt").write_text("TrackNumber:: 1\nTitle:: Hen Song\nDuration:: 5\n\nTrackNumber:: 2\nTitle:: Frog Song\nDuration:: 5\n")
    (root / "images" / "1.png").write_bytes(icon_png((255, 0, 0, 255)))
    (root / "images" / "2.png").write_bytes(icon_png((0, 255, 0, 255)))
    (root / "audio_files" / "1 - Hen Song.m4a").write_bytes(b"x")
    (root / "audio_files" / "2 - Frog Song.m4a").write_bytes(b"x")
    archives.ARCHIVES_DIR.mkdir(exist_ok=True)
    subprocess.run(["bsdtar", "--format", "7zip", "-cf", str(archives.ARCHIVES_DIR / "stories - Story[ZZZZZ].7z"), "-C", str(tmp_path / "build"), "Story"], check=True)
    body = client.get("/api/admin/icons", headers=ROOT()).json()
    assert body["total"] == 2 and sorted(i["titles"][0] for i in body["items"]) == ["Frog Song", "Hen Song"]


def icon_store_url(n):
    return f"/api/icons/{icon_store.number_icon_id(n)}.png"


# --- track icons ------------------------------------------------------------------------------------------------


def test_track_icon_by_library_id_by_upload_and_clear(client, monkeypatch):
    red = icon_png((255, 0, 0, 255))
    make_uploaded(client, monkeypatch, {"one": [("Hen", red)]})
    icon_id = client.get("/api/admin/icons", headers=ROOT()).json()["items"][0]["id"]
    slug = make(client, item="li_multi")["slug"]
    nums = [f"/api/icons/{icon_store.number_icon_id(n)}.png" for n in (1, 2, 3)]
    assert [t["iconUrl"] for t in card_of(client, slug)["tracks"]] == nums  # the default number icons

    url = f"/api/admin/cards/{slug}/tracks/2/icon"
    r = client.put(url, json={"iconId": icon_id}, headers=ROOT())
    assert r.status_code == 200, r.text
    assert [t["iconUrl"] for t in r.json()["card"]["tracks"]] == [nums[0], f"/api/icons/{icon_id}.png", nums[2]]
    assert [t["iconUrl"] for t in card_of(client, slug)["tracks"]][1] == f"/api/icons/{icon_id}.png"
    assert client.get(f"/api/icons/{icon_id}.png", headers=A()).content == red

    # By upload: a big picture is scaled to 16x16 with hard edges and stored under its hash.
    big = Image.new("RGB", (64, 64), (255, 0, 0))
    big.paste((0, 0, 255), (32, 0, 64, 64))
    buf = io.BytesIO()
    big.save(buf, "PNG")
    r = client.put(f"/api/admin/cards/{slug}/tracks/3/icon", files=up(buf.getvalue()), headers=ROOT())
    assert r.status_code == 200, r.text
    uploaded = r.json()["card"]["tracks"][2]["iconUrl"]
    img = Image.open(io.BytesIO(client.get(uploaded, headers=A()).content)).convert("RGBA")
    assert img.size == (16, 16) and img.getpixel((2, 8)) == (255, 0, 0, 255) and img.getpixel((13, 8)) == (0, 0, 255, 255)
    assert len({img.getpixel((x, 8)) for x in range(16)}) == 2  # no blending
    # The same upload again is the same icon; a small JPEG upload is kept small.
    assert client.put(f"/api/admin/cards/{slug}/tracks/1/icon", files=up(buf.getvalue()), headers=ROOT()).json()["card"]["tracks"][0]["iconUrl"] == uploaded
    small = client.put(f"/api/admin/cards/{slug}/tracks/1/icon", files=up(jpeg((8, 8)), "a.jpg", "image/jpeg"), headers=ROOT())
    assert Image.open(io.BytesIO(client.get(small.json()["card"]["tracks"][0]["iconUrl"], headers=A()).content)).size == (8, 8)
    # Uploaded icons are not part of the library of uploaded-card icons.
    assert client.get("/api/admin/icons", headers=ROOT()).json()["total"] == 1

    r = client.delete(url, headers=ROOT())
    assert r.status_code == 200 and r.json()["card"]["tracks"][1]["iconUrl"] == nums[1]  # back to the number


def test_track_icon_errors_and_admin_only(client):
    slug = make(client)["slug"]
    url = f"/api/admin/cards/{slug}/tracks/1/icon"
    assert client.put(url, json={"iconId": "0" * 32}, headers=ROOT()).status_code == 422
    assert client.put(url, json={"iconId": "../../etc/passwd"}, headers=ROOT()).status_code == 422
    assert client.put(url, json={}, headers=ROOT()).status_code == 422
    assert client.put(url, files=up(b"<svg/>"), headers=ROOT()).status_code == 422
    assert client.put(url, files=up(b"0" * (artwork.MAX_UPLOAD_BYTES + 1)), headers=ROOT()).status_code == 413
    good = client.put(url, files=up(icon_png((1, 2, 3, 255))), headers=ROOT())
    assert good.status_code == 200
    assert client.put(f"/api/admin/cards/{slug}/tracks/9/icon", files=up(icon_png((1, 2, 3, 255))), headers=ROOT()).status_code == 404
    assert client.delete(f"/api/admin/cards/{slug}/tracks/9/icon", headers=ROOT()).status_code == 404
    assert client.put("/api/admin/cards/abs-nope/tracks/1/icon", files=up(icon_png((1, 2, 3, 255))), headers=ROOT()).status_code == 404
    for headers in (A(), B()):
        assert client.put(url, files=up(icon_png((1, 2, 3, 255))), headers=headers).status_code == 403
        assert client.delete(url, headers=headers).status_code == 403


def test_track_icons_survive_refresh_until_the_track_count_changes(client):
    slug = make(client, item="li_multi")["slug"]
    for n in (1, 3):
        client.put(f"/api/admin/cards/{slug}/tracks/{n}/icon", files=up(icon_png((n, 0, 0, 255))), headers=ROOT())
    before = [t["iconUrl"] for t in card_of(client, slug)["tracks"]]
    assert before[0] != icon_store_url(1) and before[1] == icon_store_url(2) and before[2] != icon_store_url(3)
    assert client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert [t["iconUrl"] for t in card_of(client, slug)["tracks"]] == before
    # The stored tracks no longer match what Audiobookshelf says now (a different count): the icons are dropped.
    with get_db() as conn:
        stored = json.loads(conn.execute("SELECT tracks FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0])
        conn.execute("UPDATE abs_cards SET tracks = ? WHERE slug = ?", (json.dumps(stored[:2]), slug))
    assert client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert [t["iconUrl"] for t in card_of(client, slug)["tracks"]] == [icon_store_url(n) for n in (1, 2, 3)]


def test_track_icons_reach_the_offline_manifest(client):
    from backend import offline

    slug = make(client, item="li_multi")["slug"]
    card = card_of(client, slug)
    plain = offline.manifest_card(card)
    assert all(t["iconUrl"] == icon_store_url(i + 1) for i, t in enumerate(plain["tracks"]))
    client.put(f"/api/admin/cards/{slug}/tracks/1/icon", files=up(icon_png((5, 5, 5, 255))), headers=ROOT())
    with_icon = offline.manifest_card(card_of(client, slug))
    assert with_icon["tracks"][0]["iconUrl"].startswith("/api/icons/")
    assert with_icon["tracks"][0]["iconUrl"] != icon_store_url(1) and with_icon["tracks"][1]["iconUrl"] == icon_store_url(2)
    assert with_icon["version"] != plain["version"]


# --- icons on archive cards -------------------------------------------------------------------------------------


RED, BLUE = (255, 0, 0, 255), (0, 0, 255, 255)


def archive_with_icons(client, monkeypatch):
    """An uploaded card "one": track 1 has its own red icon, track 2 has none. Returns (slug, a blue icon's id)."""
    make_uploaded(client, monkeypatch, {"one": [("Hen", icon_png(RED)), ("Frog", None)]})
    slug = archives.slug_for_archive("one.7z")
    with get_db() as conn:
        conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hA', ?, 0)", (slug,))
    return slug, icon_store.store_png(icon_png(BLUE))


def icons_of(c):
    return [t["iconUrl"] for t in c["tracks"]]


def test_archive_card_icon_by_id_by_upload_and_clear(client, monkeypatch):
    slug, blue = archive_with_icons(client, monkeypatch)
    own = icons_of(card_of(client, slug))
    url = f"/api/admin/cards/{slug}/tracks/1/icon"
    r = client.put(url, json={"iconId": blue}, headers=ROOT())
    assert r.status_code == 200, r.text
    for shown in (r.json()["card"], card_of(client, slug), client.get(f"/api/cards/{slug}", headers=ROOT()).json()["card"]):
        first, second = shown["tracks"]
        assert first["iconUrl"] == f"/api/icons/{blue}.png" and first["iconChosen"] is True and first["originalIconUrl"] == own[0]
        assert second["iconUrl"] is None and "iconChosen" not in second and "originalIconUrl" not in second

    r = client.put(f"/api/admin/cards/{slug}/tracks/2/icon", files=up(icon_png((1, 2, 3, 255))), headers=ROOT())
    assert r.status_code == 200, r.text
    second = r.json()["card"]["tracks"][1]
    assert second["iconUrl"].startswith("/api/icons/") and second["originalIconUrl"] is None

    # The indexed card is not changed by laying the icons over it.
    indexed = archives.index_single_archive(archives.ARCHIVES_DIR / "one.7z")
    with get_db() as conn:
        card_overrides.apply_overrides([indexed], conn)
    assert icons_of(indexed) == own and "iconChosen" not in indexed["tracks"][0]

    # A chosen icon whose file is gone leaves the card's own.
    (icon_store.icon_dir() / f"{blue}.png").unlink()
    first = card_of(client, slug)["tracks"][0]
    assert first["iconUrl"] == own[0] and "iconChosen" not in first

    for n in (1, 2):
        assert client.delete(f"/api/admin/cards/{slug}/tracks/{n}/icon", headers=ROOT()).status_code == 200
    assert icons_of(card_of(client, slug)) == own
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM card_overrides").fetchone()[0] == 0


def test_every_edit_answers_with_the_renamed_tracks(client, monkeypatch):
    """The edit form works on from each answer: one that left the renames out made it lose a title that was put back."""
    slug, blue = archive_with_icons(client, monkeypatch)
    base = f"/api/admin/cards/{slug}"
    assert client.put(f"{base}/tracks/titles", json={"titles": {"1": "Rooster"}}, headers=ROOT()).status_code == 200
    answers = [
        client.put(f"{base}/tracks/1/icon", json={"iconId": blue}, headers=ROOT()),
        client.delete(f"{base}/tracks/1/icon", headers=ROOT()),
        client.put(f"{base}/art", files=up(icon_png((9, 9, 9, 255))), headers=ROOT()),
        client.delete(f"{base}/art", headers=ROOT()),
        client.patch(base, json={"author": "Someone"}, headers=ROOT()),
    ]
    for r in answers:
        assert r.status_code == 200, r.text
        first = r.json()["card"]["tracks"][0]
        assert (first["title"], first["originalTitle"]) == ("Rooster", "Hen"), r.request.url


def test_archive_card_icon_errors_and_admin_only(client, monkeypatch):
    slug, blue = archive_with_icons(client, monkeypatch)
    url = f"/api/admin/cards/{slug}/tracks/1/icon"
    assert client.put(url, json={"iconId": "0" * 32}, headers=ROOT()).status_code == 422
    for bad in (f"/api/admin/cards/{slug}/tracks/9/icon", "/api/admin/cards/nope/tracks/1/icon"):
        assert client.put(bad, json={"iconId": blue}, headers=ROOT()).status_code == 404
        assert client.delete(bad, headers=ROOT()).status_code == 404
    for headers in (A(), B()):
        assert client.put(url, json={"iconId": blue}, headers=headers).status_code == 403
        assert client.delete(url, headers=headers).status_code == 403
    assert "iconChosen" not in card_of(client, slug)["tracks"][0]


@pytest.mark.parametrize("order", list(itertools.permutations(("details", "art", "titles", "icons"))))
def test_archive_card_edits_do_not_clobber_each_other(client, monkeypatch, order):
    slug, blue = archive_with_icons(client, monkeypatch)
    base = f"/api/admin/cards/{slug}"
    edits = {
        "details": (lambda: client.patch(base, json={"author": "Me"}, headers=ROOT()), lambda: client.patch(base, json={"author": ""}, headers=ROOT()),
                    lambda c: c["card"].get("Author") == "Me"),
        "art": (lambda: client.put(f"{base}/art", files=up(png((50, 80))), headers=ROOT()), lambda: client.delete(f"{base}/art", headers=ROOT()),
                lambda c: (c["coverUrl"] or "").startswith("/api/card-art/")),
        "titles": (lambda: client.put(f"{base}/tracks/titles", json={"titles": {"1": "New"}}, headers=ROOT()),
                   lambda: client.put(f"{base}/tracks/titles", json={"titles": {"1": ""}}, headers=ROOT()),
                   lambda c: c["tracks"][0]["title"] == "New"),
        "icons": (lambda: client.put(f"{base}/tracks/1/icon", json={"iconId": blue}, headers=ROOT()),
                  lambda: client.delete(f"{base}/tracks/1/icon", headers=ROOT()), lambda c: c["tracks"][0].get("iconChosen") is True),
    }

    def check(on):
        shown = card_of(client, slug)
        assert {name for name, (_, _, is_set) in edits.items() if is_set(shown)} == on

    on = set()
    for name in order:
        assert edits[name][0]().status_code == 200
        on.add(name)
        check(on)
    for name in order:
        assert edits[name][1]().status_code == 200
        on.remove(name)
        check(on)
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM card_overrides").fetchone()[0] == 0


def test_icon_library_keeps_the_archive_cards_own_icon(client, monkeypatch):
    slug, blue = archive_with_icons(client, monkeypatch)
    assert client.put(f"/api/admin/cards/{slug}/tracks/1/icon", json={"iconId": blue}, headers=ROOT()).status_code == 200
    items = client.get("/api/admin/icons", headers=ROOT()).json()["items"]  # first build, with the icon already chosen
    assert [i["id"] for i in items] == [icon_store.store_png(icon_png(RED))] and items[0]["titles"] == ["Hen"]


def test_archive_card_icons_reach_the_offline_manifest(client, monkeypatch):
    from backend import offline

    fixed = {"slug": "up", "card": {"Title": "U"}, "coverUrl": None,
             "tracks": [{"num": 1, "title": "Hen", "duration": 1, "iconUrl": "/cache/up/1.png", "audioUrl": "/api/audio/up/1", "bytes": 5}]}
    assert offline.manifest_card(fixed)["version"] == "f28448ce731f4ee6"  # as before icons could be chosen

    slug, blue = archive_with_icons(client, monkeypatch)
    plain = offline.manifest_card(card_of(client, slug))
    assert all("iconUrl" not in t for t in plain["tracks"])
    client.put(f"/api/admin/cards/{slug}/tracks/2/icon", json={"iconId": blue}, headers=ROOT())
    chosen = offline.manifest_card(card_of(client, slug))
    assert chosen["tracks"][1]["iconUrl"] == f"/api/icons/{blue}.png" and "iconUrl" not in chosen["tracks"][0]
    assert chosen["version"] != plain["version"]
    client.delete(f"/api/admin/cards/{slug}/tracks/2/icon", headers=ROOT())
    assert offline.manifest_card(card_of(client, slug))["version"] == plain["version"]


# --- icons follow the tracks as shown (chapter tracks) ----------------------------------------------------------


def test_track_icons_follow_chapter_tracks(client):
    from backend import offline

    slug = make(client)["slug"]  # one file, two chapters: shown as 2 chapter tracks to a chapters client
    chapters = {"X-Lantern-Features": "chapters"}
    url = f"/api/admin/cards/{slug}/tracks/2/icon"
    # Track numbers are the displayed (chapter) numbers: 2 exists, 3 does not.
    assert client.put(f"/api/admin/cards/{slug}/tracks/3/icon", files=up(icon_png((1, 1, 1, 255))), headers=ROOT()).status_code == 404
    assert client.put(url, files=up(icon_png((9, 9, 9, 255))), headers=ROOT()).status_code == 200
    icon = next(c for c in client.get("/api/library", headers={**ROOT(), **chapters}).json()["cards"] if c["slug"] == slug)
    assert icon["tracks"][0]["iconUrl"] == icon_store_url(1) and icon["tracks"][1]["iconUrl"] != icon_store_url(2)
    assert client.get(f"/api/cards/{slug}", headers={**ROOT(), **chapters}).json()["card"]["tracks"][1]["iconUrl"] == icon["tracks"][1]["iconUrl"]
    assert client.get(f"/api/cards/{slug}?chapters=1", headers=ROOT()).json()["card"]["tracks"][1]["iconUrl"]
    # A client that sees the one file track gets no chosen icons (the lists differ): just the file's number icon.
    assert [t["iconUrl"] for t in card_of(client, slug)["tracks"]] == [icon_store_url(1)]
    shown = offline.manifest_card(offline_card := next(c for c in archives.build_library() if c["slug"] == slug), chapters=True)
    assert shown["tracks"][1]["iconUrl"] != icon_store_url(2) and shown["tracks"][0]["iconUrl"] == icon_store_url(1)
    assert offline.manifest_card(offline_card)["tracks"][0]["iconUrl"] == icon_store_url(1)
    # The export module reads the bytes by displayed number.
    from backend import abs_cards

    with get_db() as conn:
        assert abs_cards.track_icon_bytes(conn, slug, 2) and abs_cards.track_icon_bytes(conn, slug, 1) == icon_store.number_icon_bytes(1)
        assert abs_cards.track_icon_bytes(conn, "abs-nope", 1) is None
    client.delete(url, headers=ROOT())
    with get_db() as conn:
        assert abs_cards.track_icon_bytes(conn, slug, 2) == icon_store.number_icon_bytes(2)


def test_chapter_icons_dropped_when_the_displayed_count_changes(client):
    slug = make(client)["slug"]
    client.put(f"/api/admin/cards/{slug}/tracks/2/icon", files=up(icon_png((9, 9, 9, 255))), headers=ROOT())
    assert client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert client.get(f"/api/cards/{slug}?chapters=1", headers=ROOT()).json()["card"]["tracks"][1]["iconUrl"]  # same count: kept
    # Three chapters stored before, two now: the displayed count changed.
    with get_db() as conn:
        chs = json.loads(conn.execute("SELECT chapters FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0])
        conn.execute("UPDATE abs_cards SET chapters = ? WHERE slug = ?", (json.dumps(chs + [{"title": "Three", "start": 3000, "end": 3600}]), slug))
    client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT())
    assert [t["iconUrl"] for t in client.get(f"/api/cards/{slug}?chapters=1", headers=ROOT()).json()["card"]["tracks"]] == [icon_store_url(n) for n in (1, 2)]


def test_declared_oversize_body_is_refused_before_it_is_read(client, monkeypatch):
    slug = make(client)["slug"]
    # The form parser must not even run: only the Content-Length is looked at.
    async def never(self, *a, **k):
        raise AssertionError("form was parsed")

    monkeypatch.setattr("starlette.requests.Request.form", never)
    headers = {**ROOT(), "Content-Length": str(artwork.MAX_UPLOAD_BYTES + artwork.FORM_OVERHEAD_BYTES + 1), "Content-Type": "multipart/form-data; boundary=x"}
    r = client.put(f"/api/admin/cards/{slug}/art", content=b"x", headers=headers)
    assert r.status_code == 413


# --- the hidden art-shape flag (see test_abs_cards) ------------------------------------------------------------


def flag_of(slug):
    with get_db() as db:
        return db.execute("SELECT art_needs_fix FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0]


def test_hand_picked_pictures_set_the_flag_from_the_upload_and_reset_recomputes_it(client, monkeypatch):
    slug = make(client)["slug"]
    assert flag_of(slug) == 1  # the 400x400 cover
    assert client.put(f"/api/admin/cards/{slug}/art", files=up(png((400, 600))), headers=ROOT()).status_code == 200
    assert flag_of(slug) == 0
    # Sending a square one again stays flagged, though the saved card art is card-shaped.
    assert client.put(f"/api/admin/cards/{slug}/art", files=up(png((300, 300))), headers=ROOT()).status_code == 200
    assert flag_of(slug) == 1
    assert client.put(f"/api/admin/cards/{slug}/art", files=up(png((600, 400))), headers=ROOT()).status_code == 200
    assert flag_of(slug) == 1
    STATE["cover"] = png((400, 600))
    assert client.delete(f"/api/admin/cards/{slug}/art", headers=ROOT()).status_code == 200
    assert flag_of(slug) == 0
    # An AI picture is made card-shaped.
    client.put(f"/api/admin/cards/{slug}/art", files=up(png((300, 300))), headers=ROOT())
    assert flag_of(slug) == 1
    monkeypatch.setattr(image_gen, "take_preview", lambda *a: jpeg((638, 1011)))
    image_gen.apply_preview("card", slug, "p" * 32, {"id": "root", "username": "root"})
    assert flag_of(slug) == 0


def test_reset_without_a_cover_clears_the_flag(client):
    slug = make(client, item="li_nocover")["slug"]
    assert flag_of(slug) is None
    client.put(f"/api/admin/cards/{slug}/art", files=up(png((300, 300))), headers=ROOT())
    assert flag_of(slug) == 1
    client.delete(f"/api/admin/cards/{slug}/art", headers=ROOT())
    assert flag_of(slug) is None


# --- number icons are the default track artwork ----------------------------------------------------------------


def test_number_icons_are_bundled_served_and_capped(client):
    assert icon_store.number_icon_id(100) and icon_store.number_icon_id(101) is None and icon_store.number_icon_id(0) is None
    data = icon_store.number_icon_bytes(7)
    assert data[:8] == b"\x89PNG\r\n\x1a\n"
    r = client.get(icon_store_url(7), headers=A())
    assert r.status_code == 200 and r.content == data


def test_uploaded_cards_get_no_default_number_icons(client, monkeypatch):
    make_uploaded(client, monkeypatch, {"one": [("Hen", icon_png((255, 0, 0, 255)))]})
    cards = client.get("/api/library", headers=ROOT()).json()["cards"]
    for c in cards:
        if not c["slug"].startswith("abs-"):
            assert all(not t.get("iconDefault") and t.get("iconUrl") != icon_store_url(1) for t in c["tracks"])
