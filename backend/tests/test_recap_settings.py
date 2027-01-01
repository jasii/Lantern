"""Who gets the Lantern Recap: the AI must be set up, the server admin allows it, then each parent chooses for themselves and their children.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import datetime as dt

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import ai, auth, db, ratelimit, recap, routes_children, routes_recap, routes_settings
from backend.db import get_db, hash_secret


def bearer(who):
    uid, hid = who
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'parent', household_id=hid)}"}


ADMIN, ADMINS_KID = ("root", "hA"), ("kA", "hA")
PARENT, KID = ("oB", "hB"), ("kB", "hB")


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    ratelimit._attempts.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, role, admin in (("root", "admin", 1), ("kA", "kid", 0), ("oB", "parent", 0), ("kB", "kid", 0)):
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
                (uid, uid, hash_secret("pw"), role, admin),
            )
        for hid, owner, kid in (("hA", "root", "kA"), ("hB", "oB", "kB")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, ?, 0)", (hid, hid, owner))
            for uid, role in ((owner, "owner"), (kid, "kid")):
                conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))
    monkeypatch.setattr(ai, "load_settings", lambda: {"provider": "openai", "model": "", "api_key": "key"})
    # Everyone listened enough, and it is December.
    stats = lambda conn, uid, year, *a, **k: {"eligible": True, "label": f"Your {year}"}  # noqa: E731
    monkeypatch.setattr(recap, "compute_stats", stats)
    monkeypatch.setattr(recap, "compute_recap", lambda uid, year: {"eligible": True, "slides": []})

    class December(dt.date):
        @classmethod
        def today(cls):
            return cls(2026, 12, 10)

    monkeypatch.setattr(routes_recap.dt, "date", December)
    app = FastAPI()
    for r in (routes_recap.router, routes_settings.router, routes_children.router):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def shown(client, who):
    """Whether the Recap shows, checked against whether it opens."""
    status = client.get("/api/recap/status", headers=bearer(who)).json()
    assert client.get("/api/recap", headers=bearer(who)).status_code == (200 if status["show"] else 404)
    return status["show"]


def test_everyone_has_it_until_the_admin_says_otherwise(client):
    assert client.get("/api/admin/settings", headers=bearer(ADMIN)).json() == {"allowDownloads": False, "recapEnabled": True, "recapEveryone": True}
    assert all(shown(client, who) for who in (ADMIN, ADMINS_KID, PARENT, KID))


@pytest.mark.parametrize("settings", [{"provider": "openai", "model": "", "api_key": None}, {"provider": "openai", "model": "", "api_key": "key", "problem": "Wrong key"}])
def test_off_for_all_without_a_working_ai(client, monkeypatch, settings):
    monkeypatch.setattr(ai, "load_settings", lambda: settings)
    assert not any(shown(client, who) for who in (ADMIN, ADMINS_KID, PARENT, KID))
    status = client.get("/api/recap/status", headers=bearer(PARENT)).json()
    assert not status["available"] and not status["enabled"]
    # The choices people made come back once the AI works.
    assert client.get("/api/me/prefs", headers=bearer(PARENT)).json()["recapEnabled"] is True


def test_the_admin_turns_it_off_for_all_or_for_other_families(client):
    put = lambda body: client.put("/api/admin/settings", json=body, headers=bearer(ADMIN))  # noqa: E731
    assert put({"recapEveryone": False}).json() == {"allowDownloads": False, "recapEnabled": True, "recapEveryone": False}
    assert [shown(client, who) for who in (ADMIN, ADMINS_KID, PARENT, KID)] == [True, True, False, False]
    assert put({"recapEnabled": False, "recapEveryone": True}).status_code == 200
    assert not any(shown(client, who) for who in (ADMIN, ADMINS_KID, PARENT, KID))
    # Each setting changes on its own, as the apps send only one.
    assert put({"allowDownloads": True}).json() == {"allowDownloads": True, "recapEnabled": False, "recapEveryone": True}
    assert client.put("/api/admin/settings", json={"recapEnabled": True}, headers=bearer(PARENT)).status_code == 403


def test_a_parent_chooses_for_themselves_and_for_their_child(client):
    assert client.put("/api/me/prefs", json={"recapEnabled": False}, headers=bearer(PARENT)).json()["recapEnabled"] is False
    assert [shown(client, who) for who in (PARENT, KID)] == [False, True]

    rules = "/api/household/children/{}/rules"
    out = client.put(rules.format("kB"), json={"recap": False}, headers=bearer(PARENT)).json()
    assert out["recap"] is False and out["recapAvailable"] is True
    assert not shown(client, KID) and shown(client, ADMINS_KID)
    # Saving other rules leaves it alone, and a child can't turn it back on.
    assert client.put(rules.format("kB"), json={"requireApproval": True}, headers=bearer(PARENT)).json()["recap"] is False
    assert client.put("/api/me/prefs", json={"recapEnabled": True}, headers=bearer(KID)).status_code == 403
    assert client.put(rules.format("kA"), json={"recap": False}, headers=bearer(PARENT)).status_code == 404

    client.put("/api/admin/settings", json={"recapEveryone": False}, headers=bearer(ADMIN))
    assert client.get(rules.format("kB"), headers=bearer(PARENT)).json()["recapAvailable"] is False
    assert client.get(rules.format("kA"), headers=bearer(ADMIN)).json()["recapAvailable"] is True
