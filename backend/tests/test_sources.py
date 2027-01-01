"""Free audio sources (LibriVox, Internet Archive) and the import into a draft. All HTTP is mocked (httpx.MockTransport); real
ffmpeg makes the test audio, so the import tests are skipped when ffmpeg is not installed.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_sources.py
"""
import io
import json
import os
import time

os.environ.setdefault("JWT_SECRET", "x" * 48)

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import abs_import, db, ratelimit, routes_abs_import, routes_cards_create, routes_sources, sources
from backend.db import get_db, hash_secret
from backend.tests.test_abs_cards import A, ROOT
from backend.tests.test_cards_create import make_audio, needs_ffmpeg

LV_BOOK = {
    "id": "253", "title": "Pride and <em>Prejudice</em>", "description": "A <em>famous</em> novel.<br />(Summary)", "language": "English",
    "num_sections": "2", "totaltimesecs": 47204, "authors": [{"first_name": "Jane", "last_name": "Austen"}],
    "coverart_jpg": "https://archive.org/download/pp/cover.jpg", "coverart_thumbnail": "https://archive.org/download/pp/cover_thumb.jpg",
    "sections": [
        {"section_number": "2", "title": "Chapter 2", "listen_url": "https://www.archive.org/download/pp/pp_02.mp3"},
        {"section_number": "1", "title": "Chapter 1", "listen_url": "https://www.archive.org/download/pp/pp_01.mp3"},
    ],
}
IA_META = {
    "metadata": {"title": "Lady Into Fox", "creator": "David Garnett", "language": "eng", "collection": ["librivoxaudio"], "description": "<p>A fox.</p>"},
    "files": [
        {"name": "a_01_64kb.mp3", "format": "64Kbps MP3", "title": "01 - One", "size": "100", "track": "1"},
        {"name": "a_02_64kb.mp3", "format": "64Kbps MP3", "title": "02 - Two", "size": "100", "track": "2"},
        {"name": "a_01.ogg", "format": "Ogg Vorbis", "title": "01", "size": "100"},
    ],
}


def jpeg():
    out = io.BytesIO()
    Image.new("RGB", (300, 300), (200, 30, 30)).save(out, "JPEG")
    return out.getvalue()


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    ratelimit._attempts.clear()
    abs_import._cancelled.clear()
    sources._cache.clear()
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

    async def public(host):
        return not host.startswith("private")

    monkeypatch.setattr(sources, "resolves_public", public)
    app = FastAPI()
    for r in (routes_sources.router, routes_cards_create.router, routes_abs_import.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.tmp = tmp_path
        c.monkeypatch = monkeypatch
        c.calls = []
        yield c


def serve(client, routes):
    """routes: url prefix -> (status, content type, body bytes | dict) or a callable(request) -> httpx.Response."""

    def handler(request: httpx.Request) -> httpx.Response:
        client.calls.append(str(request.url))
        assert request.headers["user-agent"].startswith("Lantern/")
        for prefix, answer in routes.items():
            if str(request.url).startswith(prefix):
                if callable(answer):
                    return answer(request)
                status, kind, body = answer
                content = json.dumps(body).encode() if isinstance(body, (dict, list)) else body
                return httpx.Response(status, headers={"content-type": kind}, content=content)
        return httpx.Response(404, content=b"no")

    client.monkeypatch.setattr(sources, "_transport", httpx.MockTransport(handler))


def wait(client, job_id, timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        r = client.get(f"/api/admin/abs-import/jobs/{job_id}", headers=ROOT())
        assert r.status_code == 200, r.text
        if r.json()["status"] != "running":
            return r.json()
        time.sleep(0.2)
    raise AssertionError("job did not finish")


# ---------------------------------------------------------------------------
# Admin only, validation
# ---------------------------------------------------------------------------


def test_admin_only(client):
    serve(client, {})
    for call in (
        lambda h: client.get("/api/admin/sources/search?source=librivox&q=a", headers=h),
        lambda h: client.post("/api/admin/sources/import", json={"source": "librivox", "id": "1"}, headers=h),
    ):
        assert call(A()).status_code == 403
        assert call({}).status_code in (401, 403)
    assert client.calls == []


def test_search_rejects_bad_input(client):
    serve(client, {})
    assert client.get("/api/admin/sources/search?source=youtube&q=a", headers=ROOT()).status_code == 400
    assert client.get("/api/admin/sources/search?source=librivox&q=%22%28%29", headers=ROOT()).status_code == 400
    assert client.post("/api/admin/sources/import", json={"source": "youtube", "id": "1"}, headers=ROOT()).status_code == 422
    assert client.post("/api/admin/sources/import", json={"source": "librivox", "id": "abc"}, headers=ROOT()).status_code == 422
    assert client.post("/api/admin/sources/import", json={"source": "archive", "id": "../x"}, headers=ROOT()).status_code == 422
    assert client.calls == []


# ---------------------------------------------------------------------------
# Search
# ---------------------------------------------------------------------------


def test_librivox_search_shape_and_cache(client):
    serve(client, {"https://librivox.org/api/feed/audiobooks": (200, "application/json", {"books": [LV_BOOK]})})
    r = client.get("/api/admin/sources/search?source=librivox&q=pride", headers=ROOT())
    assert r.status_code == 200, r.text
    assert r.json() == {
        "results": [{
            "id": "253", "source": "librivox", "title": "Pride and Prejudice", "author": "Jane Austen", "description": "A famous novel.\n(Summary)",
            "language": "English", "duration": 47204, "coverUrl": "https://archive.org/download/pp/cover_thumb.jpg", "trackCount": 2,
        }],
        "page": 1, "hasMore": False,
    }
    assert "title=%5Epride" in client.calls[0]
    client.get("/api/admin/sources/search?source=librivox&q=Pride", headers=ROOT())
    assert len(client.calls) == 1  # answered from the cache


def test_librivox_nothing_found_is_empty(client):
    serve(client, {"https://librivox.org/": (404, "application/json", {"error": "Audiobooks could not be found"})})
    r = client.get("/api/admin/sources/search?source=librivox&q=zzz", headers=ROOT())
    assert r.status_code == 200 and r.json() == {"results": [], "page": 1, "hasMore": False}


def test_archive_search_shape_and_paging(client):
    docs = [{"identifier": "lady_into_fox_1011_librivox", "title": "Lady Into Fox", "creator": "David Garnett", "language": "eng", "description": ["A", "fox"]},
            {"identifier": "bad id with spaces", "title": "x"}]
    serve(client, {"https://archive.org/advancedsearch.php": (200, "application/json", {"response": {"numFound": 45, "docs": docs}})})
    r = client.get("/api/admin/sources/search?source=archive&q=fox&page=2", headers=ROOT())
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["page"] == 2 and body["hasMore"] is True
    assert body["results"] == [{
        "id": "lady_into_fox_1011_librivox", "source": "archive", "title": "Lady Into Fox", "author": "David Garnett", "description": "A fox",
        "language": "eng", "duration": None, "coverUrl": "https://archive.org/services/img/lady_into_fox_1011_librivox", "trackCount": None,
    }]
    url = client.calls[0]
    assert "librivoxaudio" in url and "mediatype%3Aaudio" in url and "page=2" in url


def test_remote_down_gives_error_json(client):
    def boom(request):
        raise httpx.ConnectError("down")

    serve(client, {"https://librivox.org/": boom})
    r = client.get("/api/admin/sources/search?source=librivox&q=pride&page=3", headers=ROOT())
    assert r.status_code == 502
    assert r.json()["results"] == [] and r.json()["page"] == 3 and r.json()["hasMore"] is False and r.json()["error"]
    serve(client, {"https://librivox.org/": (500, "text/plain", b"oops")})
    assert client.get("/api/admin/sources/search?source=librivox&q=other", headers=ROOT()).status_code == 502
    serve(client, {"https://librivox.org/": (200, "text/html", b"<html>")})
    assert client.get("/api/admin/sources/search?source=librivox&q=third", headers=ROOT()).json()["results"] == []


# ---------------------------------------------------------------------------
# SSRF
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("url", [
    "http://librivox.org/x", "https://evil.com/x", "https://librivox.org.evil.com/x", "https://evilarchive.org/x", "https://127.0.0.1/x",
    "https://user:pw@archive.org/x", "https://archive.org:8443/x", "file:///etc/passwd", "https://[::1]/x", "ftp://archive.org/x",
])
def test_check_url_refuses(url):
    with pytest.raises(sources.SourceError):
        sources.check_url(url)


def test_check_url_accepts_hosts():
    for url in ("https://librivox.org/a", "https://www.archive.org/a", "https://ia800000.us.archive.org/1/a.mp3", "https://archive.org:443/a"):
        assert sources.check_url(url)


def test_public_address():
    assert not any(sources._public_address(a) for a in ("127.0.0.1", "10.0.0.5", "192.168.1.2", "169.254.169.254", "::1", "fe80::1", "0.0.0.0", "fd00::1"))
    assert sources._public_address("8.8.8.8")


def test_redirect_to_other_host_or_private_refused(client):
    for target in ("https://evil.com/a.mp3", "http://127.0.0.1/a.mp3", "https://private.archive.org/a.mp3", "http://archive.org/a.mp3"):
        sources._cache.clear()
        serve(client, {
            "https://librivox.org/api": (302, "text/plain", b""),
        })
        client.monkeypatch.setattr(sources, "_transport", httpx.MockTransport(lambda r, t=target: (
            httpx.Response(302, headers={"location": t}) if r.url.host == "librivox.org" else httpx.Response(200, content=b"secret")
        )))
        r = client.get("/api/admin/sources/search?source=librivox&q=redir", headers=ROOT())
        assert r.status_code == 400 and r.json()["detail"] == "That address is not allowed", target


def test_redirect_loop_stops(client):
    client.monkeypatch.setattr(sources, "_transport", httpx.MockTransport(lambda r: httpx.Response(302, headers={"location": "https://librivox.org/again"})))
    r = client.get("/api/admin/sources/search?source=librivox&q=loop", headers=ROOT())
    assert r.status_code == 502


# ---------------------------------------------------------------------------
# Import
# ---------------------------------------------------------------------------


def audio_server(client, tmp_name="src"):
    clip = make_audio(client.tmp / f"{tmp_name}.mp3", 1, "mp3")

    def mp3(request):
        return httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=clip)

    return mp3


@needs_ffmpeg
def test_librivox_import_makes_draft(client):
    serve(client, {
        "https://librivox.org/api/feed/audiobooks": (200, "application/json", {"books": [LV_BOOK]}),
        "https://www.archive.org/download/pp/pp_0": audio_server(client),
        "https://archive.org/download/pp/cover.jpg": (200, "image/jpeg", jpeg()),
    })
    r = client.post("/api/admin/sources/import", json={"source": "librivox", "id": "253"}, headers=ROOT())
    assert r.status_code == 201, r.text
    job = wait(client, r.json()["jobId"])
    assert job["kind"] == "source" and job["status"] == "done"
    assert job["sourceId"] == "librivox"
    (result,) = job["results"]
    assert result["status"] == "created", result
    draft = result["draftId"]
    assert result["prefill"] == {
        "title": "Pride and Prejudice", "author": "Jane Austen", "description": "A famous novel.\n(Summary)", "language": "English",
        "coverUrl": f"/api/admin/cards/drafts/{draft}/cover",
    }
    view = client.get(f"/api/admin/cards/drafts/{draft}", headers=ROOT()).json()
    assert [t["title"] for t in view["tracks"]] == ["Chapter 1", "Chapter 2"]  # section order, not listing order
    assert view["cover"] == {"available": True, "source": "upload", "from": "librivox", "upload": True, "embedded": False, "ai": False}
    # The details are kept with the draft, for when it is picked up later.
    assert view["prefill"] == {k: v for k, v in result["prefill"].items() if k != "coverUrl"}
    (row,) = client.get("/api/admin/cards/drafts", headers=ROOT()).json()["drafts"]
    assert row["title"] == "Pride and Prejudice"
    assert client.get(f"/api/admin/cards/drafts/{draft}/cover", headers=ROOT()).status_code == 200
    assert job["done"] == job["total"] == 3
    # A draft that is gone is no longer offered.
    assert client.delete(f"/api/admin/cards/drafts/{draft}", headers=ROOT()).status_code == 200
    (result,) = wait(client, job["id"])["results"]
    assert result["status"] == "created" and not {"draftId", "prefill", "failed"} & set(result)


@needs_ffmpeg
def test_archive_import_checks_license_and_picks_one_format(client):
    serve(client, {
        "https://archive.org/metadata/lady": (200, "application/json", IA_META),
        "https://archive.org/download/lady/": audio_server(client),
        "https://archive.org/services/img/lady": (404, "text/plain", b""),
    })
    r = client.post("/api/admin/sources/import", json={"source": "archive", "id": "lady"}, headers=ROOT())
    job = wait(client, r.json()["jobId"])
    (result,) = job["results"]
    assert result["status"] == "created", result
    assert result["prefill"]["coverUrl"] is None and result["prefill"]["description"] == "A fox."
    view = client.get(f"/api/admin/cards/drafts/{result['draftId']}", headers=ROOT()).json()
    assert [t["title"] for t in view["tracks"]] == ["One", "Two"]
    assert not any(".ogg" in c for c in client.calls)


def test_archive_import_refuses_unlicensed_item(client):
    meta = {**IA_META, "metadata": {"title": "Commercial", "collection": ["opensource_audio"], "licenseurl": ""}}
    serve(client, {"https://archive.org/metadata/": (200, "application/json", meta)})
    job = wait(client, client.post("/api/admin/sources/import", json={"source": "archive", "id": "paid"}, headers=ROOT()).json()["jobId"])
    assert job["results"][0]["status"] == "error" and "not public domain" in job["results"][0]["message"]
    assert not any("/download/" in c for c in client.calls)
    assert not (client.tmp / "card_drafts").exists() or not list((client.tmp / "card_drafts").iterdir())


def test_import_refuses_non_audio_and_cleans_up(client):
    serve(client, {
        "https://librivox.org/api/feed/audiobooks": (200, "application/json", {"books": [LV_BOOK]}),
        "https://www.archive.org/download/": (200, "text/html", b"<html>login</html>"),
    })
    job = wait(client, client.post("/api/admin/sources/import", json={"source": "librivox", "id": "253"}, headers=ROOT()).json()["jobId"])
    assert job["results"][0]["status"] == "error" and "not audio" in job["results"][0]["message"]
    folder = client.tmp / "card_drafts"
    assert not folder.exists() or not list(folder.iterdir())


def test_import_refuses_redirect_to_private_host(client):
    serve(client, {
        "https://librivox.org/api/feed/audiobooks": (200, "application/json", {"books": [LV_BOOK]}),
        "https://www.archive.org/download/": lambda r: httpx.Response(302, headers={"location": "https://private.archive.org/x.mp3"}),
    })
    job = wait(client, client.post("/api/admin/sources/import", json={"source": "librivox", "id": "253"}, headers=ROOT()).json()["jobId"])
    assert job["results"][0]["status"] == "error"
    assert not any("private.archive.org" in c for c in client.calls)


def test_import_size_cap(client):
    client.monkeypatch.setattr(sources, "FILE_MAX", 1000)
    serve(client, {
        "https://librivox.org/api/feed/audiobooks": (200, "application/json", {"books": [LV_BOOK]}),
        "https://www.archive.org/download/": (200, "audio/mpeg", b"x" * 5000),
    })
    job = wait(client, client.post("/api/admin/sources/import", json={"source": "librivox", "id": "253"}, headers=ROOT()).json()["jobId"])
    assert job["results"][0]["status"] == "error" and "too large" in job["results"][0]["message"]


def test_import_unknown_book(client):
    serve(client, {"https://librivox.org/api/feed/audiobooks": (404, "application/json", {"error": "Audiobooks could not be found"})})
    job = wait(client, client.post("/api/admin/sources/import", json={"source": "librivox", "id": "999"}, headers=ROOT()).json()["jobId"])
    assert job["results"][0] == {"itemId": "999", "title": "", "status": "error", "message": "That book was not found"}


def test_one_import_at_a_time_and_cancel(client):
    import threading

    gate = threading.Event()

    # MockTransport handlers run on the event loop, so the gate is polled with await, never blocked on.
    async def handler(request):
        if request.url.host == "librivox.org":
            return httpx.Response(200, headers={"content-type": "application/json"}, content=json.dumps({"books": [LV_BOOK]}).encode())
        import asyncio

        while not gate.is_set():
            await asyncio.sleep(0.05)
        return httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=b"x" * 10)

    client.monkeypatch.setattr(sources, "_transport", httpx.MockTransport(handler))
    first = client.post("/api/admin/sources/import", json={"source": "librivox", "id": "253"}, headers=ROOT())
    assert first.status_code == 201
    assert client.post("/api/admin/sources/import", json={"source": "librivox", "id": "253"}, headers=ROOT()).status_code == 409
    cancel = client.post(f"/api/admin/abs-import/jobs/{first.json()['jobId']}/cancel", headers=ROOT())
    assert cancel.status_code == 200
    gate.set()
    time.sleep(0.5)
    job = client.get(f"/api/admin/abs-import/jobs/{first.json()['jobId']}", headers=ROOT()).json()
    assert job["status"] == "cancelled"
    folder = client.tmp / "card_drafts"
    assert not folder.exists() or not list(folder.iterdir())
