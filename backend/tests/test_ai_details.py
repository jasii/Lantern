"""Cards with no category or language: the stats list, and the AI's suggestions for them.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import json

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import ai, ai_details, routes_ai, routes_library_stats
from backend.tests.test_abs_cards import A, ROOT, env  # noqa: F401  (env is a fixture)


def card(slug, category="", languages="", title=None):
    return {"slug": slug, "card": {"Title": title or slug, "Category": category, "Languages": languages}, "tracks": [{"title": "One", "duration": 60}]}


CARDS = [card("full", "Stories", "en-us"), card("b", "music", "", "B"), card("a", "", "", "a"), card("c", " ", "es", "C")]


def test_stats_list_the_cards_with_missing_details():
    out = routes_library_stats.compute_stats(CARDS, {}, 0)
    assert [(c["slug"], c["category"], c["language"]) for c in out["missingDetails"]] == [("a", "", ""), ("b", "music", ""), ("c", "", "es")]
    assert {c["name"]: c["cards"] for c in out["categories"]} == {"uncategorized": 2, "stories": 1, "music": 1}


def test_validate_keeps_only_missing_known_values():
    missing = {"a": ["category", "language"], "b": ["language"]}
    raw = {
        "cards": [
            {"slug": "a", "category": "Stories", "language": "English", "reason": " fits\n well "},
            {"slug": "a", "category": "music"},
            {"slug": "b", "category": "stories", "language": "not a language"},
            {"slug": "nope", "category": "stories"},
            "junk",
        ]
    }
    assert ai_details.validate(raw, missing, ["music", "stories"]) == [{"slug": "a", "category": "stories", "language": "en", "reason": "fits well"}]
    assert ai_details.validate({"cards": [{"slug": "a", "category": "invented"}]}, missing, ["music"]) == []
    for bad in (None, [], {"cards": None}, {"cards": 3}):
        assert ai_details.validate(bad, missing, []) == []


@pytest.fixture()
def client(env):  # noqa: F811
    app = FastAPI()
    app.include_router(routes_ai.router)
    with TestClient(app) as c:
        yield c


def test_route_asks_only_about_missing_cards_and_needs_admin(client, monkeypatch):
    sent = {}

    def fake_chat(system, user, settings):
        sent.update(json.loads(user))
        return {"cards": [{"slug": "b", "language": "es", "reason": "Spanish title"}]}

    monkeypatch.setattr(ai_details, "build_library", lambda: CARDS)
    monkeypatch.setattr(ai_details, "chat_json", fake_chat)
    url = "/api/admin/ai/suggest-details"
    assert client.post(url, json={}, headers=A()).status_code == 403
    assert client.post(url, json={}, headers=ROOT()).status_code == 400  # no key yet
    ai.save_settings("anthropic", "", "", True, "", "sk-test-123456", False)
    r = client.post(url, json={}, headers=ROOT())
    assert r.status_code == 200, r.text
    assert r.json() == {"suggestions": [{"slug": "b", "language": "es", "reason": "Spanish title"}], "asked": 3, "total": 3}
    assert [c["slug"] for c in sent["cards"]] == ["a", "b", "c"]


def test_route_reports_an_ai_failure(client, monkeypatch):
    def boom(*_):
        raise ai.AIError("HTTP 500: down")

    monkeypatch.setattr(ai_details, "build_library", lambda: CARDS)
    monkeypatch.setattr(ai_details, "chat_json", boom)
    ai.save_settings("anthropic", "", "", True, "", "sk-test-123456", False)
    r = client.post("/api/admin/ai/suggest-details", json={}, headers=ROOT())
    assert r.status_code == 502 and "having trouble" in r.json()["detail"]
