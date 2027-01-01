"""The MCP server at /mcp: sign-in, the tool list, and a few real calls over JSON-RPC.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_mcp.py
"""
import base64
import hashlib
import io
import os
import time

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import artwork, mcp_server
from backend.db import get_db
from backend.tests.test_abs_cards import A, ROOT, env, make  # noqa: F401  (env is a fixture)

MCP_HEADERS = {"Accept": "application/json, text/event-stream", "Content-Type": "application/json"}


@pytest.fixture()
def client(env):
    from backend import routes_abs, routes_abs_cards, routes_art_upload, routes_abs_sources, routes_card_details, routes_collections, routes_library

    runtime = mcp_server.McpApp()

    async def lifespan(_app):
        async with runtime.lifespan():
            yield

    app = FastAPI(lifespan=lifespan)
    for r in (routes_abs_cards.router, routes_abs_sources.router, routes_library.router, routes_abs.router, routes_card_details.router, routes_collections.router, routes_art_upload.router):
        app.include_router(r)
    runtime.mount(app)
    with TestClient(app) as c:
        yield c


def png(size=(300, 400), color=(200, 30, 30)):
    out = io.BytesIO()
    Image.new("RGB", size, color).save(out, "PNG")
    return out.getvalue()


def send(client, link, data):
    """Uploads the way the returned curl command does: no sign-in, just the link."""
    return client.put(link["uploadUrl"], files={"file": ("pic.png", data)})


def set_art(client, slug, data):
    r = call(client, "set_card_art", {"slug": slug})
    assert not r.get("isError"), r
    return send(client, r["structuredContent"], data)


def api_token(user_id):
    raw = "yt_test_" + user_id
    with get_db() as db:
        db.execute(
            "INSERT INTO api_tokens (id, user_id, name, token_hash, created_at) VALUES (?, ?, 'AI', ?, ?)",
            ("tok-" + user_id, user_id, hashlib.sha256(raw.encode()).hexdigest(), time.time()),
        )
    return {"Authorization": f"Bearer {raw}"}


def rpc(client, method, params=None, headers=None, path="/mcp"):
    body = {"jsonrpc": "2.0", "id": 1, "method": method, **({"params": params} if params is not None else {})}
    return client.post(path, json=body, headers={**MCP_HEADERS, **(headers or {})})


def call(client, name, args=None, headers=None):
    r = rpc(client, "tools/call", {"name": name, "arguments": args or {}}, headers or ROOT())
    assert r.status_code == 200, r.text
    out = r.json()
    assert "error" not in out, out
    return out["result"]


def text_of(result):
    return next(c["text"] for c in result["content"] if c["type"] == "text")


def test_no_token_or_a_bad_one_is_401_json(client):
    for headers in ({}, {"Authorization": "Bearer nope"}, {"Authorization": "Basic abc"}, {"Authorization": "Bearer yt_unknown"}):
        r = rpc(client, "tools/list", headers=headers)
        assert r.status_code == 401 and r.json()["detail"] == "Authentication required"
        assert r.headers["www-authenticate"].startswith("Bearer")


def test_initialize_works_with_and_without_the_slash_and_with_a_device_token(client):
    token = api_token("root")
    for path in ("/mcp", "/mcp/"):
        r = rpc(
            client,
            "initialize",
            {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}},
            token,
            path=path,
        )
        assert r.status_code == 200, (path, r.text)
        assert r.json()["result"]["serverInfo"]["name"] == "Lantern"


def test_tool_list_has_the_planned_tools_and_nothing_that_deletes(client):
    tools = rpc(client, "tools/list", headers=api_token("root")).json()["result"]["tools"]
    names = {t["name"] for t in tools}
    assert {
        "list_cards", "get_card", "card_facets", "update_card_details", "get_card_art", "set_card_art", "generate_card_art",
        "apply_generated_art", "reset_card_art", "get_collection_art", "set_collection_art", "generate_collection_art",
        "apply_generated_collection_art", "list_icons", "set_track_icon", "list_collections", "create_collection",
        "update_collection", "suggest_collections", "library_stats", "listening_analytics", "weekly_digest", "listening_history",
    } <= names
    for n in names:
        assert not any(word in n for word in ("delete", "remove_", "user", "household", "token", "setting", "password")), n
    set_art = next(t for t in tools if t["name"] == "set_card_art")
    assert "curl" in set_art["description"] and set(set_art["inputSchema"]["properties"]) == {"slug"}


def test_a_parent_token_cannot_edit_but_can_read_its_stats(client):
    make(client, title="Book One")
    slug = call(client, "list_cards")["structuredContent"]["cards"][0]["slug"]
    for name, args in (("list_cards", {}), ("update_card_details", {"slug": slug, "title": "Hacked"}), ("library_stats", {}), ("create_collection", {"name": "x", "cards": []})):
        r = call(client, name, args, A())
        assert r["isError"] is True and "admin" in text_of(r).lower(), name
    ok = call(client, "listening_analytics", {"days": 7}, A())
    assert not ok.get("isError")
    assert not call(client, "weekly_digest", {}, A()).get("isError")


def test_update_card_details_changes_the_title_and_is_logged_as_mcp(client):
    slug = make(client, title="Book One")["slug"]
    r = call(client, "update_card_details", {"slug": slug, "title": "  Better Title ", "author": "New Author"})
    assert not r.get("isError"), r
    card = next(c for c in client.get("/api/library", headers=ROOT()).json()["cards"] if c["slug"] == slug)
    assert card["card"]["Title"] == "Better Title" and card["card"]["Author"] == "New Author"
    with get_db() as db:
        row = db.execute("SELECT client_name FROM activity_logs WHERE event_type = 'card_edit' AND card_slug = ?", (slug,)).fetchone()
    assert row[0] == "MCP"
    assert call(client, "update_card_details", {"slug": "missing", "title": "x"})["isError"] is True
    assert call(client, "update_card_details", {"slug": slug})["isError"] is True


def test_set_card_art_then_get_card_art_returns_an_image(client):
    slug = make(client)["slug"]
    before = call(client, "get_card", {"slug": slug})["structuredContent"]["coverUrl"]
    link = call(client, "set_card_art", {"slug": slug})["structuredContent"]
    assert link["uploadUrl"].startswith("http://testserver/api/art-upload/") and link["uploadUrl"] in link["command"]
    assert call(client, "get_card", {"slug": slug})["structuredContent"]["coverUrl"] == before  # nothing saved yet
    r = send(client, link, png())
    assert r.status_code == 200 and r.json()["slug"] == slug, r.text
    after = next(c for c in client.get("/api/library", headers=ROOT()).json()["cards"] if c["slug"] == slug)
    assert after["coverUrl"] != before and after["coverUrl"].startswith("/api/card-art/") or "abs" in after["coverUrl"]
    got = call(client, "get_card_art", {"slug": slug})
    images = [c for c in got["content"] if c["type"] == "image"]
    assert len(images) == 1 and images[0]["mimeType"] == "image/jpeg"
    pic = Image.open(io.BytesIO(base64.b64decode(images[0]["data"])))
    assert pic.size[1] <= mcp_server.SEE_IMAGE_MAX and pic.size[0] < pic.size[1]
    with get_db() as db:
        assert db.execute("SELECT client_name FROM activity_logs WHERE event_type = 'card_art_set' AND card_slug = ?", (slug,)).fetchone()[0] == "MCP"
    reset = call(client, "reset_card_art", {"slug": slug})
    assert not reset.get("isError")


def test_an_upload_link_refuses_bad_pictures_and_works_once(client):
    slug = make(client)["slug"]
    link = call(client, "set_card_art", {"slug": slug})["structuredContent"]
    assert send(client, link, b"hello").status_code == 422
    assert client.put(link["uploadUrl"], content=b"").status_code == 422
    assert send(client, link, b"A" * (artwork.MAX_UPLOAD_BYTES + 1)).status_code == 413
    # A small file that decodes to a huge canvas is refused by the same pixel cap as the upload route.
    out = io.BytesIO()
    Image.new("L", (artwork.MAX_PIXELS // 1000 + 1, 1001), 0).save(out, "PNG")
    assert send(client, link, out.getvalue()).status_code == 422
    # A refused picture leaves the link usable; a saved one uses it up.
    assert send(client, link, png()).status_code == 200
    assert send(client, link, png()).status_code == 404
    assert client.put("/api/art-upload/nope", files={"file": ("pic.png", png())}).status_code == 404
    assert call(client, "set_card_art", {"slug": "missing"})["isError"] is True
    assert call(client, "set_card_art", {"slug": slug}, A())["isError"] is True


def test_an_upload_link_expires_and_needs_its_maker_to_stay_admin(client, monkeypatch):
    from backend import routes_art_upload

    slug = make(client)["slug"]
    with monkeypatch.context() as patch:
        patch.setattr(routes_art_upload, "LIFETIME_SECONDS", -1)
        assert set_art(client, slug, png()).status_code == 404
    link = call(client, "set_card_art", {"slug": slug})["structuredContent"]
    with get_db() as db:
        db.execute("UPDATE users SET is_server_admin = 0 WHERE id = 'root'")
    assert send(client, link, png()).status_code == 404


def test_the_upload_link_uses_the_address_the_caller_used(client, monkeypatch):
    from backend import auth

    slug = make(client)["slug"]

    def url(**headers):
        return call(client, "set_card_art", {"slug": slug}, {**ROOT(), **headers})["structuredContent"]["uploadUrl"]

    # Only a trusted proxy may say the caller used https.
    assert url(Host="lantern.test", **{"X-Forwarded-Proto": "https"}).startswith("http://lantern.test/api/art-upload/")
    monkeypatch.setattr(auth, "is_trusted_proxy", lambda _peer: True)
    assert url(Host="lantern.test", **{"X-Forwarded-Proto": "https"}).startswith("https://lantern.test/api/art-upload/")
    assert url(Host="10.0.0.5:8000").startswith("http://10.0.0.5:8000/api/art-upload/")
    assert url(Host="x';id;'").startswith(mcp_server.APP_ORIGIN)


def test_the_access_log_hides_upload_links():
    import logging

    from backend.main import _HideTokens

    record = logging.LogRecord("uvicorn.access", 20, "", 0, "%s %s", ("PUT", "/api/art-upload/secret-value"), None)
    _HideTokens().filter(record)
    assert "secret-value" not in record.getMessage()


def test_collections_create_update_and_art(client):
    one = make(client, item="li_1", title="One")["slug"]
    two = make(client, item="li_2", title="Two")["slug"]
    key = call(client, "create_collection", {"name": "Bedtime", "cards": [one]})["structuredContent"]["key"]
    r = call(client, "update_collection", {"key": key, "add": [two], "name": "Night time"})
    assert not r.get("isError"), r
    cols = call(client, "list_collections")["structuredContent"]["collections"]
    col = next(c for c in cols if c["key"] == key)
    assert col["name"] == "Night time" and [c["slug"] for c in col["cards"]] == [one, two]
    call(client, "update_collection", {"key": key, "order": [two]})
    col = next(c for c in call(client, "list_collections")["structuredContent"]["collections"] if c["key"] == key)
    assert [c["slug"] for c in col["cards"]] == [two, one]
    call(client, "update_collection", {"key": key, "remove": [one]})
    col = next(c for c in call(client, "list_collections")["structuredContent"]["collections"] if c["key"] == key)
    assert [c["slug"] for c in col["cards"]] == [two]
    assert call(client, "update_collection", {"key": key, "add": ["nope"]})["isError"] is True
    assert call(client, "update_collection", {"key": key})["isError"] is True
    link = call(client, "set_collection_art", {"key": key})["structuredContent"]
    assert send(client, link, png()).json()["customArt"] is True
    assert [c for c in call(client, "get_collection_art", {"key": key})["content"] if c["type"] == "image"]
    assert not call(client, "reset_collection_art", {"key": key}).get("isError")


def test_set_track_titles_renames_and_get_card_shows_the_original(client):
    slug = make(client, item="li_multi")["slug"]
    r = call(client, "set_track_titles", {"slug": slug, "titles": {"2": " Middle "}})
    assert not r.get("isError"), r
    tracks = call(client, "get_card", {"slug": slug})["structuredContent"]["tracks"]
    assert tracks[1]["title"] == "Middle" and tracks[1]["originalTitle"] and "originalTitle" not in tracks[0]
    with get_db() as db:
        row = db.execute("SELECT client_name FROM activity_logs WHERE event_type = 'track_titles_set' AND card_slug = ?", (slug,)).fetchone()
    assert row[0] == "MCP"
    call(client, "set_track_titles", {"slug": slug, "titles": {"2": ""}})
    assert "originalTitle" not in call(client, "get_card", {"slug": slug})["structuredContent"]["tracks"][1]
    assert call(client, "set_track_titles", {"slug": slug, "titles": {"9": "x"}})["isError"] is True
    assert call(client, "set_track_titles", {"slug": slug, "titles": {"1": "x"}}, A())["isError"] is True


def test_wrong_shape_art_filter_and_flag(client):
    from backend.tests.test_abs_cards import STATE, png as cover_png

    square = make(client)["slug"]
    STATE["cover"] = cover_png((400, 600))
    tall = make(client, item="li_multi")["slug"]
    listed = call(client, "list_cards", {"wrong_shape_art": True})["structuredContent"]
    assert [c["slug"] for c in listed["cards"]] == [square] and listed["total"] == 1
    assert listed["total"] < call(client, "list_cards")["structuredContent"]["total"]
    assert call(client, "get_card", {"slug": square})["structuredContent"]["artNeedsFix"] is True
    assert call(client, "get_card", {"slug": tall})["structuredContent"]["artNeedsFix"] is False
    # Sending a square picture again keeps the card flagged; a tall one clears it.
    assert set_art(client, tall, png((300, 300))).json()["artNeedsFix"] is True
    assert set_art(client, square, png((400, 600))).json()["artNeedsFix"] is False
    listed = call(client, "list_cards", {"wrong_shape_art": True})["structuredContent"]
    assert [c["slug"] for c in listed["cards"]] == [tall]
    instructions = rpc(client, "initialize", {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}, ROOT()).json()["result"]["instructions"]
    assert "wrong_shape_art=true" in instructions and "set_card_art" in instructions
    assert "centred" in instructions and "Remove badges" in instructions
