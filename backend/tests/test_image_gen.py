"""AI picture making: settings, provider calls (mocked), preview then apply, and key safety.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_image_gen.py
"""
import base64
import io
import json
import os
import threading
import time

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import ai, artwork, image_gen, routes_ai, routes_art, routes_card_details, routes_collections
from backend.tests.test_abs_cards import A, ROOT, env, make  # noqa: F401  (env is a fixture)
from backend.tests.test_card_art import card_of, jpeg, up

KEY = "sk-secret-key-ABCD1234"


class FakeResp:
    def __init__(self, payload):
        self.payload = payload

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def read(self, n=-1):
        return json.dumps(self.payload).encode()


class FakeOpener:
    def __init__(self, payload):
        self.payload, self.calls = payload, []

    def open(self, req, timeout=None):
        self.calls.append({"url": req.full_url, "headers": dict(req.header_items()), "body": json.loads(req.data or b"{}"), "timeout": timeout})
        return FakeResp(self.payload)


def picture_b64():
    out = io.BytesIO()
    Image.new("RGB", (400, 600), (200, 40, 40)).save(out, "PNG")
    return base64.b64encode(out.getvalue()).decode()


@pytest.fixture()
def client(env, monkeypatch):
    monkeypatch.setattr(image_gen, "CACHE_DIR", env.cache)
    app = FastAPI()
    for r in (routes_card_details.router, routes_collections.router, routes_ai.router, routes_art.router):
        app.include_router(r)
    from backend import routes_abs, routes_abs_cards, routes_abs_sources, routes_library

    for r in (routes_abs_cards.router, routes_abs_sources.router, routes_library.router, routes_abs.router):
        app.include_router(r)
    image_gen._busy = threading.Lock()
    with TestClient(app) as c:
        c.cache, c.seen = env.cache, env.seen
        yield c


def configure(client, provider="openai", key=KEY, **extra):
    r = client.put("/api/admin/ai/image-settings", json={"provider": provider, "api_key": key, **extra}, headers=ROOT())
    assert r.status_code == 200, r.text
    return r.json()


def fake(monkeypatch, provider="openai"):
    if provider == "openai":
        payload = {"data": [{"b64_json": picture_b64()}]}
    else:
        payload = {"candidates": [{"content": {"parts": [{"text": "hi"}, {"inlineData": {"mimeType": "image/png", "data": picture_b64()}}]}}]}
    opener = FakeOpener(payload)
    monkeypatch.setattr(ai, "_OPENER", opener)
    return opener


# --- settings ---------------------------------------------------------------------------------------------------


def test_settings_never_return_the_key_and_need_admin(client):
    assert client.get("/api/admin/ai/image-settings", headers=ROOT()).json()["ready"] is False
    out = configure(client)
    assert KEY not in json.dumps(out) and out["has_key"] and out["key_last4"] == "1234" and out["ready"]
    assert out["defaultModel"] == "gpt-image-2.6-flare" and "picture-book" in out["style"]
    assert KEY not in client.get("/api/admin/ai/image-settings", headers=ROOT()).text
    assert client.get("/api/admin/ai/image-settings", headers=A()).status_code == 403
    assert client.put("/api/admin/ai/image-settings", json={"provider": "openai"}, headers=A()).status_code == 403
    assert client.put("/api/admin/ai/image-settings", json={"provider": "nope"}, headers=ROOT()).status_code == 400


def test_key_is_kept_cleared_and_not_moved_to_another_provider(client):
    configure(client)
    kept = client.put("/api/admin/ai/image-settings", json={"provider": "openai", "model": "gpt-image-2.6-flare", "style": "oil paint"}, headers=ROOT()).json()
    assert kept["has_key"] and kept["style"] == "oil paint"
    assert client.put("/api/admin/ai/image-settings", json={"provider": "gemini"}, headers=ROOT()).json()["has_key"] is False
    configure(client, "openai")
    assert client.put("/api/admin/ai/image-settings", json={"provider": "openai", "clear_key": True}, headers=ROOT()).json()["has_key"] is False
    off = client.put("/api/admin/ai/image-settings", json={"provider": ""}, headers=ROOT()).json()
    assert off["ready"] is False


def test_text_key_is_used_when_same_provider_and_no_image_key(client, monkeypatch):
    ai.save_settings("gemini", "", "", True, "", KEY, False)
    out = configure(client, "gemini", key=None)
    assert out["ready"] and out["uses_text_key"] and out["key_last4"] == "1234"
    opener = fake(monkeypatch, "gemini")
    slug = make(client)["slug"]
    assert client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).status_code == 200
    assert opener.calls[0]["headers"]["X-goog-api-key"] == KEY
    # A different text provider is not borrowed from.
    ai.save_settings("anthropic", "", "", True, "", "other-key", False)
    assert client.get("/api/admin/ai/image-settings", headers=ROOT()).json()["ready"] is False


# --- generate -> preview -> apply ------------------------------------------------------------------------------


def test_openai_card_preview_then_apply(client, monkeypatch):
    configure(client)
    opener = fake(monkeypatch)
    slug = make(client)["slug"]
    before = card_of(client, slug)["coverUrl"]
    r = client.post(f"/api/admin/cards/{slug}/art/generate", json={"extra": "with a fox"}, headers=ROOT())
    assert r.status_code == 200, r.text
    pid, url = r.json()["previewId"], r.json()["url"]
    assert KEY not in r.text and url == f"/api/admin/art-previews/{pid}.jpg"
    call = opener.calls[0]
    assert call["url"].endswith("/v1/images/generations") and call["timeout"] == 180
    assert call["body"]["model"] == "gpt-image-2.6-flare" and call["body"]["size"] == "1024x1536"
    assert "Book One" in call["body"]["prompt"] and "with a fox" in call["body"]["prompt"] and "badges or other text" in call["body"]["prompt"]
    assert call["headers"]["Authorization"] == f"Bearer {KEY}"
    shown = client.get(url, headers=ROOT())
    assert shown.status_code == 200 and Image.open(io.BytesIO(shown.content)).size == artwork.CARD_SIZE
    assert client.get(url, headers=A()).status_code == 403
    assert client.get(f"/api/admin/art-previews/{pid}.png", headers=ROOT()).status_code == 404
    assert card_of(client, slug)["coverUrl"] == before  # a preview changes nothing yet
    applied = client.post(f"/api/admin/cards/{slug}/art/apply", json={"previewId": pid}, headers=ROOT())
    assert applied.status_code == 200, applied.text
    assert applied.json()["card"]["coverUrl"] != before
    assert client.get(url, headers=ROOT()).status_code == 404  # deleted after apply
    assert client.post(f"/api/admin/cards/{slug}/art/apply", json={"previewId": pid}, headers=ROOT()).status_code == 404


def test_gemini_call_shape(client, monkeypatch):
    configure(client, "gemini", model="gemini-nano-banana-2.1")
    opener = fake(monkeypatch, "gemini")
    slug = make(client)["slug"]
    assert client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).status_code == 200
    call = opener.calls[0]
    assert call["url"].endswith("/models/gemini-nano-banana-2.1:generateContent") and KEY not in call["url"]
    cfg = call["body"]["generationConfig"]
    assert cfg["responseModalities"] == ["IMAGE"] and cfg["imageConfig"]["aspectRatio"] == "2:3" and call["timeout"] == 180


def test_collection_preview_then_apply_and_wrong_target(client, monkeypatch):
    configure(client)
    fake(monkeypatch)
    s1 = make(client)["slug"]
    key = client.post("/api/admin/collections", json={"name": "Space", "slugs": [s1]}, headers=ROOT()).json()["key"]
    other = client.post("/api/admin/collections", json={"name": "Sea", "slugs": [s1]}, headers=ROOT()).json()["key"]
    pid = client.post(f"/api/admin/collections/{key}/art/generate", json={}, headers=ROOT()).json()["previewId"]
    # A preview belongs to its target: not another collection, not a card.
    assert client.post(f"/api/admin/collections/{other}/art/apply", json={"previewId": pid}, headers=ROOT()).status_code == 404
    assert client.post(f"/api/admin/cards/{s1}/art/apply", json={"previewId": pid}, headers=ROOT()).status_code == 404
    ok = client.post(f"/api/admin/collections/{key}/art/apply", json={"previewId": pid}, headers=ROOT())
    assert ok.status_code == 200 and ok.json()["customArt"] is True and ok.json()["coverUrl"].startswith("/api/collection-art/")
    assert client.post("/api/admin/collections/999/art/generate", headers=ROOT()).status_code == 404


def test_bad_and_expired_preview_ids(client, monkeypatch):
    configure(client)
    fake(monkeypatch)
    slug = make(client)["slug"]
    pid = client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).json()["previewId"]
    for bad in ("../../etc/passwd", "x", "a" * 70, "no/slash/here/aaaaaaaa", ""):
        assert client.post(f"/api/admin/cards/{slug}/art/apply", json={"previewId": bad}, headers=ROOT()).status_code == 404
    assert client.post(f"/api/admin/cards/{slug}/art/apply", json={"previewId": "A" * 22}, headers=ROOT()).status_code == 404
    assert client.post(f"/api/admin/cards/{slug}/art/apply", json={"previewId": pid}, headers=A()).status_code == 403
    old = time.time() - image_gen.PREVIEW_TTL - 5
    os.utime(image_gen.preview_dir() / f"{pid}.jpg", (old, old))
    assert client.get(f"/api/admin/art-previews/{pid}.jpg", headers=ROOT()).status_code == 404
    assert client.post(f"/api/admin/cards/{slug}/art/apply", json={"previewId": pid}, headers=ROOT()).status_code == 404
    image_gen.sweep_previews()  # the next generation removes it
    assert not (image_gen.preview_dir() / f"{pid}.jpg").exists()


def test_generate_needs_setup_admin_and_a_real_card(client, monkeypatch):
    slug = make(client)["slug"]
    assert client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).status_code == 400
    configure(client)
    fake(monkeypatch)
    assert client.post(f"/api/admin/cards/{slug}/art/generate", headers=A()).status_code == 403
    assert client.post("/api/admin/cards/nope/art/generate", headers=ROOT()).status_code == 404


def test_one_at_a_time_and_rate_limit(client, monkeypatch):
    configure(client)
    fake(monkeypatch)
    slug = make(client)["slug"]
    assert image_gen._busy.acquire(blocking=False)
    assert client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).status_code == 429
    image_gen._busy.release()
    monkeypatch.setattr(image_gen, "GENERATE_LIMIT_PER_HOUR", 2)
    codes = [client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).status_code for _ in range(3)]
    assert codes == [200, 200, 429]


def test_provider_errors_are_in_plain_words_without_the_key(client, monkeypatch):
    configure(client)

    class Boom:
        def open(self, req, timeout=None):
            raise ai.AIError(f"HTTP 401: Incorrect API key provided: {KEY}")

    monkeypatch.setattr(ai, "_OPENER", Boom())
    slug = make(client)["slug"]
    r = client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT())
    assert r.status_code == 502 and KEY not in r.text and "accept the API key" in r.text
    # A reply with no picture, or not a picture, is a clean 502.
    for payload in ({"data": []}, {"data": [{"b64_json": base64.b64encode(b"junk").decode()}]}):
        monkeypatch.setattr(ai, "_OPENER", FakeOpener(payload))
        assert client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).status_code == 502


def test_shared_save_helpers_and_upload_routes(client):
    slug = make(client)["slug"]
    user = {"id": "root", "username": "root"}
    art = artwork.compose_upload_art(jpeg())
    before = card_of(client, slug)["coverUrl"]
    card = image_gen.save_card_art(slug, art, user, "MCP")
    assert card["slug"] == slug and card["coverUrl"] != before
    with pytest.raises(LookupError):
        image_gen.save_card_art("nope", art, user)
    with pytest.raises(LookupError):
        image_gen.save_collection_art("999", art, user)
    r = client.put(f"/api/admin/cards/{slug}/art", files=up(jpeg()), headers=ROOT())
    assert r.status_code == 200
    assert client.put("/api/admin/cards/nope/art", files=up(jpeg()), headers=ROOT()).status_code == 404


def test_empty_style_uses_default(client):
    out = client.put("/api/admin/ai/image-settings", json={"provider": "openai", "api_key": KEY, "style": "  "}, headers=ROOT()).json()
    assert out["style"] == image_gen.DEFAULT_IMAGE_STYLE


def test_double_apply_saves_once(client, monkeypatch):
    configure(client)
    fake(monkeypatch)
    slug = make(client)["slug"]
    pid = client.post(f"/api/admin/cards/{slug}/art/generate", headers=ROOT()).json()["previewId"]
    saved = []
    real = image_gen.save_card_art
    monkeypatch.setattr(image_gen, "save_card_art", lambda *a, **k: saved.append(1) or real(*a, **k))
    codes = []
    ts = [threading.Thread(target=lambda: codes.append(client.post(f"/api/admin/cards/{slug}/art/apply", json={"previewId": pid}, headers=ROOT()).status_code)) for _ in range(2)]
    [t.start() for t in ts]
    [t.join() for t in ts]
    assert sorted(codes) == [200, 404] and len(saved) == 1


def test_oversize_reply_and_network_errors_become_ai_errors(monkeypatch):
    class Big:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def read(self, n=-1):
            return b"0" * n

    class Opener:
        def open(self, req, timeout=None):
            return Big()

    monkeypatch.setattr(ai, "_OPENER", Opener())
    with pytest.raises(ai.AIError):
        ai._request("https://x.test", {"Authorization": "Bearer " + KEY}, {})

    import http.client

    class Broken:
        def open(self, req, timeout=None):
            raise http.client.IncompleteRead(KEY.encode())

    monkeypatch.setattr(ai, "_OPENER", Broken())
    with pytest.raises(ai.AIError) as err:
        ai._request("https://x.test", {"Authorization": "Bearer " + KEY}, {})
    assert KEY not in str(err.value)
