"""Player layouts: validation, presets, child ownership, kid 403 and the field on the session user.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import auth, db, player_layout, ratelimit, routes_auth, routes_children, routes_recap
from backend.db import get_db, hash_secret

FLAGS = player_layout.FLAGS


def add_user(conn, uid, name, role="parent"):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, 0)",
        (uid, name, hash_secret("pw"), role),
    )


def bearer(uid, hid):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'parent', household_id=hid)}"}


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    ratelimit._attempts.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, name, role in (("oA", "ownerA", "parent"), ("kA", "Bo", "kid"), ("oB", "ownerB", "parent"), ("kB", "kidB", "kid")):
            add_user(conn, uid, name, role)
        for hid, owner in (("hA", "oA"), ("hB", "oB")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, ?, 0)", (hid, hid, owner))
        for hid, uid, role in (("hA", "oA", "owner"), ("hA", "kA", "kid"), ("hB", "oB", "owner"), ("hB", "kB", "kid")):
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))
    app = FastAPI()
    for r in (routes_auth.router, routes_children.router, routes_children.me_router, routes_recap.router):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def put_child(client, kid, body, who=("oA", "hA")):
    return client.put(f"/api/household/children/{kid}/player-layout", json=body, headers=bearer(*who))


# --- resolve and presets -------------------------------------------------------------------------


def test_unset_is_standard():
    assert player_layout.resolve(None) == {"preset": "standard", **{f: True for f in FLAGS}}


def test_presets_match_the_plan():
    r = player_layout.resolve({"preset": "simple"})
    assert not any(r[f] for f in ("canSeek", "showVolume", "showSpeed", "showRepeat", "showSleep", "showTrackList"))
    assert all(r[f] for f in ("showScrubber", "showPrevNext", "showTrackIcon"))
    d = player_layout.resolve({"preset": "driving"})
    assert [f for f in FLAGS if d[f]] == ["showPrevNext"]
    b = player_layout.resolve({"preset": "bedtime"})
    assert [f for f in FLAGS if b[f]] == ["showScrubber", "showSleep", "showTrackIcon"]


def test_repeat_is_on_for_standard_and_custom_only():
    on = [p for p in player_layout.PRESETS if player_layout.PRESETS[p]["showRepeat"]]
    assert on == ["standard", "custom"]
    assert player_layout.FLAGS.index("showRepeat") == player_layout.FLAGS.index("showSpeed") + 1


def test_custom_is_standard_plus_overrides_and_flags_override_presets():
    assert player_layout.resolve({"preset": "custom", "showSpeed": False})["showSpeed"] is False
    assert player_layout.resolve({"preset": "custom"})["showVolume"] is True
    assert player_layout.resolve('{"preset":"simple","showVolume":true}')["showVolume"] is True


def test_resolve_ignores_garbage():
    assert player_layout.resolve("not json")["preset"] == "standard"
    assert player_layout.resolve({"preset": "nope", "canSeek": "yes"})["canSeek"] is True


# --- validation ----------------------------------------------------------------------------------


def test_unknown_preset_is_400(client):
    assert put_child(client, "kA", {"preset": "turbo"}).status_code == 400


def test_non_bool_flag_is_400(client):
    assert put_child(client, "kA", {"preset": "custom", "showSpeed": "no"}).status_code == 400
    assert put_child(client, "kA", {"preset": "custom", "showSpeed": 0}).status_code == 400


def test_unknown_keys_dropped(client):
    r = put_child(client, "kA", {"preset": "custom", "showSpeed": False, "evil": True})
    assert r.status_code == 200
    assert "evil" not in r.json()
    with get_db() as conn:
        stored = conn.execute("SELECT value FROM user_prefs WHERE user_id = 'kA' AND key = 'player_layout'").fetchone()["value"]
    assert "evil" not in stored


def test_non_object_body_rejected(client):
    r = client.put("/api/household/children/kA/player-layout", json=["x"], headers=bearer("oA", "hA"))
    assert r.status_code == 422 or r.status_code == 400


# --- child endpoints -----------------------------------------------------------------------------


def test_get_default_then_put_round_trip(client):
    h = bearer("oA", "hA")
    got = client.get("/api/household/children/kA/player-layout", headers=h).json()
    assert got["preset"] == "standard"
    assert put_child(client, "kA", {"preset": "driving"}).json()["showVolume"] is False
    again = client.get("/api/household/children/kA/player-layout", headers=h).json()
    assert again["preset"] == "driving" and again["showPrevNext"] is True


def test_other_household_child_not_found(client):
    assert put_child(client, "kB", {"preset": "simple"}).status_code == 404
    assert client.get("/api/household/children/kB/player-layout", headers=bearer("oA", "hA")).status_code == 404


def test_kid_cannot_set_own_or_child_layout(client):
    assert put_child(client, "kA", {"preset": "simple"}, who=("kA", "hA")).status_code == 403
    r = client.put("/api/me/player-layout", json={"preset": "simple"}, headers=bearer("kA", "hA"))
    assert r.status_code == 403


# --- own layout and session user -----------------------------------------------------------------


def test_adult_sets_own_layout_and_session_shows_it(client):
    h = bearer("oA", "hA")
    r = client.put("/api/me/player-layout", json={"preset": "bedtime"}, headers=h)
    assert r.status_code == 200 and r.json()["preset"] == "bedtime"
    user = client.get("/api/auth/me", headers=h).json()["user"]
    assert user["playerLayout"]["preset"] == "bedtime"
    assert user["playerLayout"]["showSleep"] is True


def test_session_user_defaults_to_standard_and_child_sees_parents_choice(client):
    assert client.get("/api/auth/me", headers=bearer("kA", "hA")).json()["user"]["playerLayout"]["preset"] == "standard"
    put_child(client, "kA", {"preset": "driving"})
    assert client.get("/api/auth/me", headers=bearer("kA", "hA")).json()["user"]["playerLayout"]["preset"] == "driving"


def test_login_response_has_layout(client):
    r = client.post("/api/auth/login", json={"username": "ownerA", "password": "pw"})
    assert r.status_code == 200, r.text
    assert r.json()["user"]["playerLayout"]["preset"] == "standard"


def test_hiding_the_support_button_is_kept_per_account(client):
    hidden = lambda uid, hid: client.get("/api/auth/me", headers=bearer(uid, hid)).json()["user"]["supportHidden"]
    assert hidden("oA", "hA") is False
    assert client.put("/api/me/prefs", json={"supportHidden": True}, headers=bearer("oA", "hA")).json()["supportHidden"] is True
    assert hidden("oA", "hA") is True
    assert hidden("oB", "hB") is False
