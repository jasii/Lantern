"""Audiobookshelf servers (the outgoing direction): storing them, and browsing them with a mocked remote.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import base64
import logging
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_source_client, auth, db, ratelimit, routes_abs_sources
from backend.db import get_db, hash_secret

KEY = "sekret-key-ABCD1234"
URL = "https://abs.example.test"

ITEMS = [
    {"id": f"li_{i}", "media": {"duration": 3600.0 * i, "metadata": {"title": f"Book {i}", "authorName": "Ann Author" if i % 2 else "Bob Writer", "seriesName": "Saga #1" if i < 3 else ""}}}
    for i in range(1, 8)
]


def remote_handler(seen: list[httpx.Request]):
    def handle(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        path = request.url.path
        if path == "/ping":
            assert "authorization" not in request.headers
            return httpx.Response(200, json={"success": True})
        if request.headers.get("authorization") != f"Bearer {KEY}":
            return httpx.Response(401, json={"error": "no"})
        if path == "/api/me":
            return httpx.Response(200, json={"username": "root"})
        if path == "/api/libraries":
            return httpx.Response(200, json={"libraries": [{"id": "lib1", "name": "Books", "mediaType": "book"}, {"id": "lib2", "name": "Pods", "mediaType": "podcast"}]})
        if path == "/api/libraries/lib1/filterdata":
            return httpx.Response(200, json={"authors": [{"id": "au1", "name": "Ann Author"}], "series": [{"id": "se1", "name": "Saga"}]})
        if path == "/api/libraries/lib1/items":
            p = request.url.params
            limit, page = int(p["limit"]), int(p["page"])
            results = ITEMS
            if "filter" in p:
                assert p["filter"] == "authors." + base64.b64encode(b"au1").decode()
                results = [i for i in ITEMS if i["media"]["metadata"]["authorName"] == "Ann Author"]
            chunk = results[page * limit : (page + 1) * limit] if limit else results
            return httpx.Response(200, json={"results": chunk, "total": len(results), "limit": limit, "page": page})
        if path == "/api/libraries/lib1/search":
            q = request.url.params["q"].lower()
            if q == "flood":
                assert request.url.params["limit"] == "100"
                return httpx.Response(200, json={"book": [{"libraryItem": ITEMS[0]}] * 100})
            if q == "names":
                near = {"id": "li_x", "media": {"metadata": {"title": "Near", "authorName": "Ann Authorson", "seriesName": "Sagas #1"}}}
                multi = {"id": "li_y", "media": {"metadata": {"title": "Multi", "authorName": "Cy Co, Ann Author", "seriesName": "Saga #2, Other #1"}}}
                return httpx.Response(200, json={"book": [{"libraryItem": x} for x in (near, multi)]})
            return httpx.Response(200, json={"book": [{"libraryItem": i} for i in ITEMS if q in i["media"]["metadata"]["title"].lower()]})
        if path == "/api/items/li_1":
            return httpx.Response(
                200,
                json={
                    "id": "li_1",
                    "media": {
                        "duration": 3600,
                        "metadata": {
                            "title": "Book 1",
                            "authors": [{"id": "au1", "name": "Ann Author"}],
                            "narrators": ["Nia"],
                            "series": [{"id": "se1", "name": "Saga", "sequence": "1"}],
                            "genres": ["Fantasy"],
                            "description": "<p>A <b>tale</b>.</p>",
                        },
                        "chapters": [{"id": 0, "start": 0, "end": 1800, "title": "One"}, {"id": 1, "start": 1800, "end": 3600, "title": "Two"}],
                        "audioFiles": [{"index": 1, "duration": 3600, "metadata": {"filename": "a.m4b", "path": "/secret/a.m4b"}}],
                    },
                },
            )
        if path == "/api/items/li_svg/cover":
            return httpx.Response(200, content=b"<svg onload=alert(1)/>", headers={"content-type": "image/svg+xml"})
        if path == "/api/items/li_big/cover":
            return httpx.Response(200, content=b"x", headers={"content-type": "image/png", "content-length": str(10 * 1024 * 1024)})
        if path == "/api/items/li_stream/cover":
            async def chunks():
                for _ in range(6):
                    yield b"x" * (1024 * 1024)

            return httpx.Response(200, content=chunks(), headers={"content-type": "image/png"})
        if path == "/api/items/li_1/cover":
            return httpx.Response(200, content=b"\x89PNGdata", headers={"content-type": "image/png"})
        return httpx.Response(404)

    return handle


@pytest.fixture()
def env(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    ratelimit._attempts.clear()
    routes_abs_sources._cache.clear()
    db.init_db()
    seen: list[httpx.Request] = []
    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(remote_handler(seen)))
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, name, role, admin in (("root", "root", "admin", 1), ("par", "parent", "parent", 0)):
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
                (uid, name, hash_secret("pw"), role, admin),
            )
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('h', 'h', 'root', 0)")
        for uid, role in (("root", "owner"), ("par", "parent")):
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('h', ?, ?, 0)", (uid, role))
    app = FastAPI()
    app.include_router(routes_abs_sources.router)
    with TestClient(app) as c:
        c.seen = seen
        yield c


def hdr(uid="root"):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'admin', household_id='h')}"}


def add(client, **over):
    body = {"name": "Home", "baseUrl": URL + "/", "apiKey": KEY, **over}
    r = client.post("/api/admin/abs-sources", json=body, headers=hdr())
    assert r.status_code == 201, r.text
    return r.json()


def link(source_id, item_id, slug):
    with get_db() as conn:
        conn.execute("INSERT INTO abs_card_links (source_id, item_id, card_slug) VALUES (?, ?, ?)", (source_id, item_id, slug))


def test_non_admin_403(env):
    s = add(env)
    sid = s["id"]
    calls = [
        ("get", "/api/admin/abs-sources", None),
        ("post", "/api/admin/abs-sources", {"name": "x", "baseUrl": URL, "apiKey": "k"}),
        ("patch", f"/api/admin/abs-sources/{sid}", {"name": "y"}),
        ("delete", f"/api/admin/abs-sources/{sid}", None),
        ("post", f"/api/admin/abs-sources/{sid}/test", None),
        ("get", f"/api/admin/abs-sources/{sid}/libraries", None),
        ("get", f"/api/admin/abs-sources/{sid}/libraries/lib1/items", None),
        ("get", f"/api/admin/abs-sources/{sid}/items/li_1", None),
        ("get", f"/api/admin/abs-sources/{sid}/items/li_1/cover", None),
    ]
    for method, url, body in calls:
        r = env.request(method, url, json=body, headers=hdr("par"))
        assert r.status_code == 403, (method, url, r.status_code)
        assert env.request(method, url, json=body).status_code == 401


def test_key_is_write_only(env, caplog):
    caplog.set_level(logging.DEBUG)
    s = add(env)
    assert s["baseUrl"] == URL and s["hasKey"] is True
    assert KEY not in str(s) and "apiKey" not in s
    assert KEY not in env.get("/api/admin/abs-sources", headers=hdr()).text
    # Edit without the key keeps it; an empty key keeps it too.
    r = env.patch(f"/api/admin/abs-sources/{s['id']}", json={"name": "Renamed", "apiKey": ""}, headers=hdr())
    assert r.status_code == 200 and r.json()["name"] == "Renamed" and KEY not in r.text
    assert env.post(f"/api/admin/abs-sources/{s['id']}/test", headers=hdr()).json()["ok"] is True
    # A new key replaces it.
    r = env.patch(f"/api/admin/abs-sources/{s['id']}", json={"apiKey": "other-key-zzzz"}, headers=hdr())
    assert "other-key-zzzz" not in r.text
    bad = env.post(f"/api/admin/abs-sources/{s['id']}/test", headers=hdr()).json()
    assert bad["ok"] is False and bad["error"] == "The API key was refused"
    assert KEY not in caplog.text and "other-key-zzzz" not in caplog.text
    with get_db() as conn:
        assert KEY not in str([tuple(r) for r in conn.execute("SELECT * FROM activity_logs")])


@pytest.mark.parametrize("url", ["ftp://x.test", "abs.example.test", "javascript:alert(1)", "http://", "http://u:p@x.test", ""])
def test_bad_url_is_422(env, url):
    r = env.post("/api/admin/abs-sources", json={"name": "x", "baseUrl": url, "apiKey": "k"}, headers=hdr())
    assert r.status_code == 422
    assert env.get("/api/admin/abs-sources", headers=hdr()).json()["sources"] == []


def test_edit_validates_and_resets_status(env):
    s = add(env)
    assert env.patch(f"/api/admin/abs-sources/{s['id']}", json={"baseUrl": "gopher://x"}, headers=hdr()).status_code == 422
    env.post(f"/api/admin/abs-sources/{s['id']}/test", headers=hdr())
    got = env.get("/api/admin/abs-sources", headers=hdr()).json()["sources"][0]
    assert got["lastOkAt"] and got["lastError"] is None
    r = env.patch(f"/api/admin/abs-sources/{s['id']}", json={"baseUrl": "http://elsewhere.test/", "apiKey": KEY}, headers=hdr())
    assert r.json()["baseUrl"] == "http://elsewhere.test" and r.json()["lastOkAt"] is None
    # The stored key never goes to an address it was not given for.
    for body in ({"baseUrl": "http://third.test"}, {"baseUrl": "http://third.test", "apiKey": ""}):
        refused = env.patch(f"/api/admin/abs-sources/{s['id']}", json=body, headers=hdr())
        assert refused.status_code == 400 and "API key" in refused.json()["detail"]
    assert env.get("/api/admin/abs-sources", headers=hdr()).json()["sources"][0]["baseUrl"] == "http://elsewhere.test"
    # Sending the same address again is no change.
    assert env.patch(f"/api/admin/abs-sources/{s['id']}", json={"baseUrl": "http://elsewhere.test"}, headers=hdr()).status_code == 200
    assert env.patch("/api/admin/abs-sources/nope", json={"name": "x"}, headers=hdr()).status_code == 404


def test_delete_removes_links(env):
    s = add(env)
    link(s["id"], "li_1", "AAAAA")
    assert env.delete(f"/api/admin/abs-sources/{s['id']}", headers=hdr()).status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM abs_card_links").fetchone()[0] == 0
    assert env.delete(f"/api/admin/abs-sources/{s['id']}", headers=hdr()).status_code == 404


def test_unreachable_is_clear(env, monkeypatch):
    def boom(request):
        raise httpx.ConnectError("secret detail " + KEY)

    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(boom))
    s = add(env)
    r = env.post(f"/api/admin/abs-sources/{s['id']}/test", headers=hdr())
    assert r.status_code == 200 and r.json()["error"] == "Couldn't reach the server"
    r = env.get(f"/api/admin/abs-sources/{s['id']}/libraries", headers=hdr())
    assert r.status_code == 502 and r.json()["detail"] == "Couldn't reach the server"
    assert KEY not in r.text
    assert env.get("/api/admin/abs-sources", headers=hdr()).json()["sources"][0]["lastError"] == "Couldn't reach the server"


def test_key_refused_on_browse(env):
    s = add(env, apiKey="wrong")
    r = env.get(f"/api/admin/abs-sources/{s['id']}/libraries", headers=hdr())
    assert r.status_code == 502 and r.json()["detail"] == "The API key was refused"


def test_libraries_only_books(env):
    s = add(env)
    libs = env.get(f"/api/admin/abs-sources/{s['id']}/libraries", headers=hdr()).json()["libraries"]
    assert libs == [{"id": "lib1", "name": "Books"}]
    assert env.get(f"/api/admin/abs-sources/{s['id']}/libraries/lib1/filters", headers=hdr()).json()["authors"][0]["name"] == "Ann Author"


def test_items_paging_passes_through(env):
    s = add(env)
    base = f"/api/admin/abs-sources/{s['id']}/libraries/lib1/items"
    r = env.get(base, params={"page": 2, "limit": 3}, headers=hdr()).json()
    assert [i["id"] for i in r["items"]] == ["li_4", "li_5", "li_6"] and r["total"] == 7 and r["page"] == 2
    asked = [q for q in env.seen if q.url.path.endswith("/items")][-1].url.params
    assert asked["page"] == "1" and asked["limit"] == "3"  # ABS pages from 0
    assert r["items"][0]["coverUrl"] == f"/api/admin/abs-sources/{s['id']}/items/li_4/cover"
    assert KEY not in str(r)


def test_author_filter_and_both_filters_422(env):
    s = add(env)
    base = f"/api/admin/abs-sources/{s['id']}/libraries/lib1/items"
    r = env.get(base, params={"author": "au1"}, headers=hdr()).json()
    assert {i["author"] for i in r["items"]} == {"Ann Author"}
    assert env.get(base, params={"author": "au1", "series": "se1"}, headers=hdr()).status_code == 422


def test_search_and_already_added(env):
    s = add(env)
    link(s["id"], "li_2", "BBBBB")
    base = f"/api/admin/abs-sources/{s['id']}/libraries/lib1/items"
    r = env.get(base, params={"q": "book 2"}, headers=hdr()).json()
    assert [(i["id"], i["added"], i["cardSlug"]) for i in r["items"]] == [("li_2", True, "BBBBB")]
    assert [q for q in env.seen if q.url.path.endswith("/search")][-1].url.params["q"] == "book 2"
    # Flag on a plain page.
    page = env.get(base, params={"limit": 3}, headers=hdr()).json()["items"]
    assert [i["added"] for i in page] == [False, True, False]
    # Filters on the flag are paged locally.
    new = env.get(base, params={"added": "new", "limit": 4, "page": 2}, headers=hdr()).json()
    assert new["total"] == 6 and [i["id"] for i in new["items"]] == ["li_6", "li_7"]
    only = env.get(base, params={"added": "added"}, headers=hdr()).json()
    assert [i["id"] for i in only["items"]] == ["li_2"]
    both = env.get(base, params={"q": "book", "author": "au1", "added": "new"}, headers=hdr()).json()
    assert {i["author"] for i in both["items"]} == {"Ann Author"} and "li_2" not in {i["id"] for i in both["items"]}


def test_item_detail(env):
    s = add(env)
    link(s["id"], "li_1", "CCCCC")
    d = env.get(f"/api/admin/abs-sources/{s['id']}/items/li_1", headers=hdr()).json()
    assert d["title"] == "Book 1" and d["authors"] == ["Ann Author"] and d["narrators"] == ["Nia"]
    assert d["series"] == [{"name": "Saga", "sequence": "1"}] and d["genres"] == ["Fantasy"]
    assert "tale" in d["description"] and "<" not in d["description"]
    assert d["duration"] == 3600 and [c["title"] for c in d["chapters"]] == ["One", "Two"]
    assert d["tracks"][0]["title"] == "a.m4b" and "/secret" not in str(d)
    assert d["added"] is True and d["cardSlug"] == "CCCCC"
    assert env.get(f"/api/admin/abs-sources/{s['id']}/items/..%2Fme", headers=hdr()).status_code in (404, 502)


def test_cover_is_proxied_not_redirected(env):
    s = add(env)
    r = env.get(f"/api/admin/abs-sources/{s['id']}/items/li_1/cover", headers=hdr(), follow_redirects=False)
    assert r.status_code == 200 and r.content == b"\x89PNGdata" and r.headers["content-type"] == "image/png"
    assert "location" not in r.headers and KEY not in str(r.headers)
    assert r.headers["x-content-type-options"] == "nosniff" and r.headers["content-security-policy"] == "default-src 'none'"
    missing = env.get(f"/api/admin/abs-sources/{s['id']}/items/li_9/cover", headers=hdr())
    assert missing.status_code == 502


def test_422_never_echoes_the_key(env):
    s = add(env)
    long_key = "K" * 2500
    for r in (
        env.post("/api/admin/abs-sources", json={"name": "x", "baseUrl": URL, "apiKey": long_key}, headers=hdr()),
        env.post("/api/admin/abs-sources", json={"baseUrl": URL, "apiKey": KEY}, headers=hdr()),  # name missing
        env.post("/api/admin/abs-sources", json={"name": "x", "baseUrl": "nope", "apiKey": KEY}, headers=hdr()),
        env.patch(f"/api/admin/abs-sources/{s['id']}", json={"apiKey": long_key}, headers=hdr()),
        env.patch(f"/api/admin/abs-sources/{s['id']}", json={"baseUrl": "nope", "apiKey": KEY}, headers=hdr()),
    ):
        assert r.status_code == 422
        assert "KKKK" not in r.text and KEY not in r.text
        assert all(set(e) <= {"type", "loc", "msg"} for e in r.json()["detail"])
    assert "too long" in env.post("/api/admin/abs-sources", json={"name": "x", "baseUrl": URL, "apiKey": long_key}, headers=hdr()).text


def test_cover_refuses_svg_and_big(env):
    s = add(env)
    base = f"/api/admin/abs-sources/{s['id']}/items"
    assert env.get(f"{base}/li_svg/cover", headers=hdr()).status_code == 502
    r = env.get(f"{base}/li_big/cover", headers=hdr())
    assert r.status_code == 502 and "too large" in r.json()["detail"]


def test_cover_stream_aborts_past_cap(env):
    s = add(env)
    with pytest.raises(abs_source_client.AbsError):
        env.get(f"/api/admin/abs-sources/{s['id']}/items/li_stream/cover", headers=hdr())


def test_search_filter_is_exact_names(env):
    s = add(env)
    base = f"/api/admin/abs-sources/{s['id']}/libraries/lib1/items"
    r = env.get(base, params={"q": "names", "author": "au1"}, headers=hdr()).json()
    assert [i["id"] for i in r["items"]] == ["li_y"]
    r = env.get(base, params={"q": "names", "series": "se1"}, headers=hdr()).json()
    assert [i["id"] for i in r["items"]] == ["li_y"]
    assert "authors" not in r["items"][0] and "seriesNames" not in r["items"][0]


def test_search_truncated_flag(env):
    s = add(env)
    base = f"/api/admin/abs-sources/{s['id']}/libraries/lib1/items"
    r = env.get(base, params={"q": "flood", "limit": 10}, headers=hdr()).json()
    assert r["truncated"] is True and r["total"] == 100
    assert env.get(base, params={"q": "book 2"}, headers=hdr()).json()["truncated"] is False
    assert env.get(base, headers=hdr()).json()["truncated"] is False


def test_full_lists_cached_and_forgotten_on_edit(env):
    s = add(env)
    base = f"/api/admin/abs-sources/{s['id']}/libraries/lib1/items"

    def fetches():
        return len([q for q in env.seen if q.url.path.endswith("/items") and q.url.params["limit"] == "0"])

    env.get(base, params={"added": "new", "page": 1}, headers=hdr())
    env.get(base, params={"added": "new", "page": 2, "limit": 2}, headers=hdr())
    env.get(base, params={"added": "added"}, headers=hdr())
    assert fetches() == 1
    env.patch(f"/api/admin/abs-sources/{s['id']}", json={"name": "Again"}, headers=hdr())
    env.get(base, params={"added": "new"}, headers=hdr())
    assert fetches() == 2
    env.delete(f"/api/admin/abs-sources/{s['id']}", headers=hdr())
    assert not routes_abs_sources._cache
