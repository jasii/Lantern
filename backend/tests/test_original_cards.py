import asyncio
import io
import json
import logging
import os
import subprocess
import time

os.environ.setdefault("JWT_SECRET", "x" * 48)

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import abs_cards, abs_import, archives, cards_create, db, original_cards, ratelimit, sources
from backend import routes_abs_import, routes_library, routes_original_cards
from backend.db import get_db, hash_secret
from backend.tests.test_abs_cards import A, ROOT
from backend.tests.test_cards_create import make_audio, needs_ffmpeg

CARD = "Ab3_x"
SIG = "SECRETLINKSIG42"
MEDIA_SIG = "SECRETMEDIASIG77"
LINK = f"https://yoto.io/{CARD}?sig={SIG}"
PAGE = f"https://yoto.io/{CARD}"
CDN = "https://media.yotoplay.com/a/"


def media(name):
    return f"{CDN}{name}?Signature={MEDIA_SIG}"


def picture(size=(16, 16), fmt="PNG"):
    out = io.BytesIO()
    Image.new("RGB", size, (10, 200, 30)).save(out, fmt)
    return out.getvalue()


def card_data(tracks=None, **extra):
    if tracks is None:
        tracks = [
            {"title": "One", "trackUrl": media("1"), "duration": 8, "display": {"icon16x16": media("i1")}},
            {"title": "Two / \u0007two", "trackUrl": media("2"), "duration": 3},
        ]
    return {
        "cardId": CARD, "title": "The Fox", "createdAt": "2024-01-02T03:04:05.000Z",
        "metadata": {"author": "A. Writer", "description": "About\na fox.", "category": "stories", "languages": ["en"],
                     "cover": {"imageL": media("cover")}},
        "content": {"version": "1", "chapters": [{"title": "Chapter", "display": {"icon16x16": media("ic")}, "tracks": tracks}]},
        **extra,
    }


def page(card="default", **props):
    data = {"props": {"pageProps": {"card": card_data() if card == "default" else card, **props}}}
    return f'<html><script id="__NEXT_DATA__" type="application/json">{json.dumps(data)}</script></html>'.encode()


@pytest.fixture()
def env(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    cache = tmp_path / "cache"
    cache.mkdir()
    for mod in (archives, abs_cards, routes_library):
        monkeypatch.setattr(mod, "CACHE_DIR", cache)
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "archives")
    monkeypatch.setattr(original_cards, "RETRY_DELAY", 0)
    ratelimit._attempts.clear()
    abs_cards._last_cards = []
    abs_import._cancelled.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, name, role, admin in (("root", "root", "admin", 1), ("pa", "parentA", "parent", 0)):
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
                (uid, name, hash_secret("pw"), role, admin),
            )
        # hA gets new cards automatically, hB does not.
        for hid, owner, auto in (("hA", "root", 1), ("hB", "pa", 0)):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at, auto_new_cards) VALUES (?, ?, ?, 0, ?)", (hid, hid, owner, auto))
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'owner', 0)", (hid, owner))
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")

    async def public(host):
        return not host.startswith("private")

    monkeypatch.setattr(sources, "resolves_public", public)
    app = FastAPI()
    for r in (routes_original_cards.router, routes_abs_import.router, routes_library.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.tmp = tmp_path
        c.monkeypatch = monkeypatch
        c.calls = []
        yield c


def serve(client, routes):
    """routes: URL without its query -> (status, content type, bytes), or a list of those (one per call, the last repeats),
    or an async callable(request)."""

    async def handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        client.calls.append(url)
        assert request.headers["user-agent"] == "Mozilla/5.0"
        answer = routes.get(url.split("?")[0], (404, "text/plain", b"no"))
        if isinstance(answer, list):
            answer = answer.pop(0) if len(answer) > 1 else answer[0]
        if callable(answer):
            return await answer(request)
        status, kind, body = answer
        headers = {"location": kind} if status in (301, 302) else {"content-type": kind}
        return httpx.Response(status, headers=headers, content=body)

    client.monkeypatch.setattr(sources, "_transport", httpx.MockTransport(handler))


def good_routes(client, **over):
    mp3 = make_audio(client.tmp / "one.mp3", 8, "mp3")
    m4a = make_audio(client.tmp / "two.m4a", 3, "m4a")
    routes = {
        PAGE: (200, "text/html", page()),
        CDN + "1": (200, "audio/mpeg", mp3),
        CDN + "2": (200, "audio/x-m4a", m4a),
        CDN + "cover": (200, "image/jpeg", picture((40, 60), "JPEG")),
        CDN + "i1": (200, "image/png", picture((16, 16))),
        CDN + "ic": (200, "application/octet-stream", picture((24, 24), "GIF")),
    }
    routes.update({CDN + k if k != "page" else PAGE: v for k, v in over.items()})
    return routes, mp3, m4a


def post(client, link=LINK, headers=None):
    return client.post("/api/admin/original-cards", json={"link": link}, headers=ROOT() if headers is None else headers)


def wait(client, job_id, timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        r = client.get(f"/api/admin/abs-import/jobs/{job_id}", headers=ROOT())
        assert r.status_code == 200, r.text
        assert SIG not in r.text and MEDIA_SIG not in r.text
        if r.json()["status"] != "running" and job_id not in abs_import._tasks:
            return r.json()
        time.sleep(0.05)
    raise AssertionError("job did not finish")


def run(client, link=LINK):
    r = post(client, link)
    assert r.status_code == 201, r.text
    assert r.json()["cardId"] == CARD
    return wait(client, r.json()["jobId"])


def assert_nothing_kept(client):
    assert not list((client.tmp / "archives").glob("*"))
    work = client.tmp / "original_cards"
    assert not work.exists() or not list(work.iterdir())
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM household_card_shares").fetchone()[0] == 0
    assert original_cards._links == {}


def assert_secret_free(client, *texts):
    """No file under the data folder (database, logs, caches, index) and none of the given texts holds a signature."""
    for path in client.tmp.rglob("*"):
        if path.is_file():
            raw = path.read_bytes()
            assert SIG.encode() not in raw and MEDIA_SIG.encode() not in raw, path
    for text in texts:
        assert SIG not in text and MEDIA_SIG not in text


def shares():
    with get_db() as conn:
        return sorted(r[0] for r in conn.execute("SELECT household_id FROM household_card_shares"))


# ---------------------------------------------------------------------------
# Links, permissions, validation
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("link", [
    LINK, f"HTTPS://YOTO.IO/{CARD}?a=1", f"https://www.yoto.io/{CARD}?a", f"https://yoto.io:443/{CARD}?a=1",
    f"https://share.yoto.co/p/{CARD}?a=1#x", f"https://www.share.yoto.co/p/{CARD}?a=1",
])
def test_links_accepted(link):
    assert original_cards.card_id_from_link(link) == CARD


@pytest.mark.parametrize("link", [
    "", CARD, PAGE, PAGE + "?", PAGE + "#?a=1", f"http://yoto.io/{CARD}?a=1", f"https://yoto.io:444/{CARD}?a=1",
    f"https://u@yoto.io/{CARD}?a=1", f"https://u:p@yoto.io/{CARD}?a=1", f"https://evil.com/{CARD}?a=1",
    f"https://yoto.io.evil.com/{CARD}?a=1", f"https://evil.com\\@yoto.io/{CARD}?a=1", f"https://yoto.io/p/{CARD}?a=1",
    f"https://share.yoto.co/{CARD}?a=1", f"https://yoto.io/{CARD}/?a=1", "https://yoto.io/abcd?a=1", "https://yoto.io/abcdef?a=1",
    "https://yoto.io/ab.de?a=1", "https://yoto.io/abcd\u00e9?a=1", "https://yoto.io?a=1", PAGE + "?a=" + "x" * 2048,
])
def test_links_refused(link):
    with pytest.raises(original_cards.OriginalCardError):
        original_cards.card_id_from_link(link)


def test_admin_only_and_bad_link(env):
    serve(env, {})
    # A family with adding turned off is refused like anyone who is not the admin.
    with get_db() as conn:
        conn.execute("UPDATE households SET add_cards = 'off'")
    assert post(env, headers=A()).status_code == 403
    assert post(env, headers={}).status_code in (401, 403)
    r = post(env, CARD)
    assert r.status_code == 400 and "whole link" in r.json()["detail"]
    assert env.calls == []


def test_validation_errors_do_not_echo(env, capsys):
    for kwargs in (
        {"json": {"link": [LINK]}}, {"json": {"url": LINK}}, {"json": LINK}, {"json": {"link": {"x": LINK}}},
        {"content": '{"link": "' + LINK, "headers": {**ROOT(), "content-type": "application/json"}},
        {"content": LINK, "headers": {**ROOT(), "content-type": "text/plain"}},
    ):
        r = env.post("/api/admin/original-cards", **{"headers": ROOT(), **kwargs})
        assert r.status_code in (400, 422) and SIG not in r.text, r.text
    assert_secret_free(env, capsys.readouterr().out)


# ---------------------------------------------------------------------------
# The import
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_happy_path(env, capsys, caplog):
    caplog.set_level(logging.DEBUG)
    routes, mp3, m4a = good_routes(env)
    serve(env, routes)
    job = run(env)
    assert job["kind"] == "original" and job["status"] == "done" and job["total"] == 3 == job["done"]
    assert job["items"] == [{"itemId": CARD}]
    result = job["results"][0]
    assert result["status"] == "created", result
    assert result == {"itemId": CARD, "cardId": CARD, "title": "The Fox", "status": "created", "slug": result["slug"]}

    card = next(c for c in archives.build_library() if c["slug"] == result["slug"])
    meta = card["card"]
    assert meta["CardID"] == CARD and meta["Title"] == "The Fox" and meta["Author"] == "A. Writer"
    assert meta["Category"] == "stories" and meta["Description"] == "About a fox." and meta["CreatedAt"] == "2024-01-02T03:04:05.000Z"
    assert card["coverUrl"].endswith("cover_image.jpg")
    one, two = card["tracks"]
    assert (one["title"], two["title"]) == ("One", "Two / two")
    assert abs(one["duration"] - 8) < 0.5 and abs(two["duration"] - 3) < 0.5
    assert one["audioFileName"] == "1 - One.mp3" and two["audioFileName"] == "2 - Two two.m4a"
    assert one["bytes"] == len(mp3) and two["bytes"] == len(m4a)
    assert one["iconUrl"] and two["iconUrl"]

    archive = next((env.tmp / "archives").glob("*.7z"))
    out = env.tmp / "out"
    out.mkdir()
    subprocess.run(["bsdtar", "-xf", str(archive), "-C", str(out)], check=True)
    root = out / "The Fox"
    assert (root / "audio_files" / "2 - Two two.m4a").read_bytes() == m4a
    assert (root / "audio_files" / "1 - One.mp3").read_bytes() == mp3
    assert Image.open(root / "images" / "1.png").size == (16, 16)
    assert Image.open(root / "images" / "2.png").size == (24, 24)  # the chapter's icon, kept at its size
    assert {"card.txt", "tracks.txt", "playlist.json", "manifest.json"} <= {p.name for p in root.iterdir()}
    assert not list((env.tmp / "original_cards").iterdir())

    logs = env.get("/api/admin/abs-import/jobs", headers=ROOT()).text
    assert_secret_free(env, capsys.readouterr().out, caplog.text, logs)

    calls = len(env.calls)
    r = post(env)
    assert r.status_code == 200 and r.json() == {"exists": True, "cardId": CARD, "slug": result["slug"], "title": "The Fox"}
    assert len(env.calls) == calls


@needs_ffmpeg
def test_shared_like_a_card_made_from_audio(env):
    routes, *_ = good_routes(env)
    serve(env, routes)
    assert run(env)["results"][0]["status"] == "created"
    assert shares() == ["hA"]  # hA gets new cards automatically, hB does not
    archives.build_library()
    assert shares() == ["hA"]


@needs_ffmpeg
def test_page_redirect_to_the_same_card(env):
    routes, *_ = good_routes(env, page=(302, f"https://share.yoto.co/p/{CARD}", b""))
    routes[f"https://share.yoto.co/p/{CARD}"] = (200, "text/html", page())
    serve(env, routes)
    assert run(env)["results"][0]["status"] == "created"


@needs_ffmpeg
def test_retry_and_bad_pictures(env):
    routes, mp3, _ = good_routes(env, cover=(200, "image/jpeg", b"not a picture"), i1=(500, "text/plain", b""),
                                 ic=(200, "image/png", picture((2000, 2000))))
    routes[CDN + "1"] = [(503, "text/plain", b""), (200, "application/octet-stream", mp3)]
    serve(env, routes)
    result = run(env)["results"][0]
    assert result["status"] == "created", result
    card = next(c for c in archives.build_library() if c["slug"] == result["slug"])
    assert card["coverUrl"] is None and [t["iconUrl"] for t in card["tracks"]] == [None, None]
    assert card["tracks"][0]["audioFileName"] == "1 - One.mp3"


def fails(env, routes, expect, capsys, caplog=None):
    serve(env, routes)
    job = run(env)
    result = job["results"][0]
    assert result["status"] == "error" and expect in result["message"], result
    assert "Yoto" not in result["message"]
    assert_nothing_kept(env)
    out = capsys.readouterr().out
    assert_secret_free(env, out, caplog.text if caplog else "")
    return out


@pytest.mark.parametrize("body,expect", [
    (page(None), "Hold the card to the phone"),
    (page(contentId="Zzzzz"), "different card"),
    (page(card_data(cardId="Zzzzz")), "different card"),
    (b"<html></html>", "could not be read"),
    (b'<script id="__NEXT_DATA__">{nope</script>', "could not be read"),
    (page(card_data([])), "no audio"),
    (page(card_data([{"title": "x"}])), "nothing to download"),
    (page(card_data([{"trackUrl": "yoto:#abc"}])), "nothing to download"),
    (page(card_data([{"trackUrl": media("1"), "type": "stream"}])), "stream"),
    (page(card_data([{"trackUrl": media("1")}] * (cards_create.MAX_CARD_TRACKS + 1))), "too many tracks"),
    (page({"title": 5, "metadata": [], "content": {"chapters": "no"}}), "no audio"),
])
def test_bad_pages(env, capsys, caplog, body, expect):
    fails(env, {PAGE: (200, "text/html", body)}, expect, capsys, caplog)


@pytest.mark.parametrize("target", [
    f"https://yoto.io/Zzzzz?sig={SIG}", f"https://evil.com/{CARD}?sig={SIG}", f"http://yoto.io/{CARD}",
])
def test_page_hop_elsewhere_refused(env, capsys, target):
    fails(env, {PAGE: (302, target, b"")}, "not allowed", capsys)
    assert len(env.calls) == 1


def test_private_address_refused(env, capsys):
    url = f"https://private.yotoplay.com/x?Signature={MEDIA_SIG}"
    fails(env, {PAGE: (200, "text/html", page(card_data([{"trackUrl": url}])))}, "not one Lantern can download from", capsys)
    assert len(env.calls) == 1


def test_unknown_media_host_named_in_the_log(env, capsys):
    url = f"https://cdn.example.net/secretpath?Signature={MEDIA_SIG}"
    out = fails(env, {PAGE: (200, "text/html", page(card_data([{"trackUrl": url}])))}, "doesn't download from", capsys)
    assert "'cdn.example.net'" in out and "secretpath" not in out
    assert len(env.calls) == 1


def test_media_redirect_to_another_host_refused(env, capsys):
    routes = {PAGE: (200, "text/html", page()), CDN + "1": (302, f"https://cdn.example.net/x?Signature={MEDIA_SIG}", b"")}
    fails(env, routes, "not one Lantern can download from", capsys)
    assert not any("example.net" in u for u in env.calls)


@needs_ffmpeg
@pytest.mark.parametrize("second,expect", [
    ((404, "text/plain", b""), "could not be downloaded (404)"),
    ((500, "text/plain", b""), "Try again"),
    ((200, "text/html", b"<html>"), "not audio"),
    ((200, "audio/mpeg", b"#EXTM3U\nhttp://127.0.0.1/x\n"), "not audio"),
    ((200, "audio/mpeg", b"ID3" + b"\x00" * 100), "not audio"),
])
def test_a_failed_track_leaves_nothing(env, capsys, caplog, second, expect):
    routes, *_ = good_routes(env)
    routes[CDN + "2"] = second
    fails(env, routes, expect, capsys, caplog)


@needs_ffmpeg
def test_short_audio_and_network_errors(env, capsys, caplog):
    routes, mp3, _ = good_routes(env)
    routes[CDN + "1"] = (200, "audio/mpeg", make_audio(env.tmp / "short.mp3", 2, "mp3"))
    for p in env.tmp.glob("*.m*"):
        p.unlink()
    fails(env, routes, "much shorter", capsys, caplog)

    async def down(request):
        raise httpx.ReadError(f"broke {request.url}")

    routes[CDN + "1"] = down
    env.calls.clear()
    fails(env, routes, "Try again", capsys, caplog)
    assert sum(u.startswith(CDN + "1?") for u in env.calls) == original_cards.ATTEMPTS


@needs_ffmpeg
def test_unexpected_error_prints_no_address(env, capsys):
    async def boom(request):
        raise RuntimeError(f"boom {request.url}")

    routes, *_ = good_routes(env, **{"1": boom})
    out = fails(env, routes, "Couldn't add this card", capsys)
    assert "RuntimeError" in out


def test_one_at_a_time_and_cancel(env, capsys):
    async def hang(request):
        async def body():
            while True:
                yield b"ID3" + b"\x00" * (256 * 1024)
                await asyncio.sleep(0.05)

        return httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=body())

    serve(env, {PAGE: (200, "text/html", page()), CDN + "1": hang})
    r = post(env)
    assert r.status_code == 201
    job_id = r.json()["jobId"]
    second = post(env)
    assert second.status_code == 409 and SIG not in second.text
    time.sleep(0.3)
    assert env.post(f"/api/admin/abs-import/jobs/{job_id}/cancel", headers=ROOT()).status_code == 200
    job = wait(env, job_id)
    assert job["status"] == "cancelled" and job["results"] == []
    assert_nothing_kept(env)
    assert_secret_free(env, capsys.readouterr().out)
