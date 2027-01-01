"""Whose history and statistics an adult's plays count for: validation, and every way of reporting listening."""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import json
import time

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import auth, db, ratelimit, routes_abs, routes_auth, routes_children, routes_streams, sharing
from backend.db import get_db, hash_secret
from backend.listening_for import get_listening_for, listeners
from backend.offline import sync_events

CARD = {"slug": "a", "card": {"Title": "A"}, "tracks": [{"num": 1, "title": "One", "duration": 600.0}]}
PASSWORD_HASH = hash_secret("pw")  # made once: hashing is slow on purpose
PEOPLE = (("oA", "hA", "owner"), ("pA", "hA", "parent"), ("k1", "hA", "kid"), ("k2", "hA", "kid"), ("oB", "hB", "owner"), ("kB", "hB", "kid"))


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    ratelimit._attempts.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, _, role in PEOPLE:
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, 0)",
                (uid, uid, PASSWORD_HASH, "kid" if role == "kid" else "parent"),
            )
        for hid, owner in (("hA", "oA"), ("hB", "oB")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, ?, 0)", (hid, hid, owner))
        for uid, hid, role in PEOPLE:
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))
        conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hB', 'pA', 'parent', 0)")
        sharing.share_cards(conn, ["hA", "hB"], ["a"])
    monkeypatch.setattr(routes_abs, "get_card_by_slug", lambda slug: CARD if slug == "a" else None)
    monkeypatch.setattr(routes_abs, "_visible_card", lambda user, slug: CARD if slug == "a" else None)
    app = FastAPI()
    for r in (routes_auth.router, routes_children.router, routes_children.me_router, routes_streams.router, routes_abs.router):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def bearer(uid, hid="hA"):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'parent', household_id=hid)}"}


def choose(client, me, children, who=("pA", "hA"), **more):
    return client.put("/api/me/listening-for", json={"me": me, "children": children, **more}, headers=bearer(*who))


def beat(client, uid="pA", hid="hA", session="s1"):
    """Two reports ten seconds apart."""
    body = {"session_id": session, "card_slug": "a", "card_title": "A", "track_num": 1, "position_sec": 30, "duration_sec": 600, "state": "playing"}
    assert client.post("/api/streams/heartbeat", json=body, headers=bearer(uid, hid)).status_code == 200
    with get_db() as conn:
        conn.execute("UPDATE active_streams SET last_heartbeat_at = last_heartbeat_at - 10 WHERE session_id = ?", (session,))
    assert client.post("/api/streams/heartbeat", json=body, headers=bearer(uid, hid)).status_code == 200


def heard():
    """Seconds by person in the play history, checked against the per-card totals."""
    with get_db() as conn:
        plays = {r["user_id"]: (r["n"], round(r["s"])) for r in conn.execute("SELECT user_id, COUNT(*) AS n, SUM(listen_sec) AS s FROM play_sessions GROUP BY user_id")}
        stats = {r["user_id"]: (r["play_count"], round(r["total_listen_sec"])) for r in conn.execute("SELECT * FROM listening_stats")}
    assert plays == stats
    return plays


def places():
    with get_db() as conn:
        return {r["user_id"] for r in conn.execute("SELECT user_id FROM playback_progress")}


def test_unset_counts_for_the_adult_only(client):
    assert client.get("/api/auth/me", headers=bearer("pA")).json()["user"]["listeningFor"] == {"me": True, "children": [], "usesDailyTime": False}
    beat(client)
    assert heard() == {"pA": (1, 10)}


@pytest.mark.parametrize(
    "me, children, expected",
    [(True, ["k1"], {"pA", "k1"}), (True, ["k1", "k2"], {"pA", "k1", "k2"}), (False, ["k2"], {"k2"}), (True, [], {"pA"})],
)
def test_plays_are_saved_for_everyone_picked(client, me, children, expected):
    assert choose(client, me, children).json() == {"me": me, "children": children, "usesDailyTime": False}
    assert client.get("/api/auth/me", headers=bearer("pA")).json()["user"]["listeningFor"] == {"me": me, "children": children, "usesDailyTime": False}
    beat(client)
    assert heard() == {uid: (1, 10) for uid in expected}
    assert places() == {"pA"}  # the place in the book stays with the account that played it


def test_offline_listening_follows_the_choice(client):
    choose(client, False, ["k1"])
    end = time.time() - 60
    event = {"id": "e1", "slug": "a", "track": 1, "position": 40, "seconds": 40, "startedAt": end - 40, "endedAt": end}
    user = {"id": "pA", "role": "parent", "household_id": "hA", "household_role": "parent"}
    assert sync_events(user, "phone", [event], [CARD])["accepted"] == 1
    assert sync_events(user, "phone", [event], [CARD])["duplicates"] == 1
    assert heard() == {"k1": (1, 40)}
    assert places() == {"pA"}


def test_audiobookshelf_sessions_follow_the_choice(client):
    choose(client, True, ["k1"])
    with get_db() as conn:
        conn.execute("INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at) VALUES ('s9', 'pA', 'a', 600, ?)", (time.time(),))
    r = client.post("/api/session/s9/sync", json={"currentTime": 25, "timeListened": 25}, headers=bearer("pA"))
    assert r.status_code == 200, r.text
    assert heard() == {"pA": (1, 25), "k1": (1, 25)}


def resting(client, uid):
    return client.get("/api/auth/me", headers=bearer(uid)).json()["user"]["rest"]


def play_a_minute(client, uid="pA", session="s9"):
    with get_db() as conn:
        conn.execute("INSERT OR IGNORE INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at) VALUES (?, ?, 'a', 600, ?)", (session, uid, time.time()))
    assert client.post(f"/api/session/{session}/sync", json={"timeListened": 61}, headers=bearer(uid)).status_code == 200


def limit_to_a_minute(client):
    rules = client.put("/api/household/children/k1/rules", json={"dailyLimitMinutes": 1}, headers=bearer("pA"))
    assert rules.status_code == 200, rules.text


def test_the_childs_daily_time_is_left_alone_unless_chosen(client):
    limit_to_a_minute(client)
    choose(client, True, ["k1"])
    play_a_minute(client)
    play_a_minute(client)
    assert heard() == {"pA": (1, 122), "k1": (1, 122)}  # still in the history and statistics
    assert resting(client, "k1") is None
    play_a_minute(client, "k1", "s1")  # their own listening always counts
    assert resting(client, "k1")["reason"] == "daily_limit"


def test_it_uses_up_the_childs_daily_time_when_chosen(client):
    limit_to_a_minute(client)
    assert choose(client, False, ["k1"], usesDailyTime=True).json() == {"me": False, "children": ["k1"], "usesDailyTime": True}
    for _ in range(2):  # the parent is never stopped by the child's limit
        play_a_minute(client)
    assert resting(client, "k1")["reason"] == "daily_limit"
    assert resting(client, "k2") is None


def test_changing_it_in_the_middle_of_a_play_counts_only_the_rest(client):
    limit_to_a_minute(client)
    choose(client, False, ["k1"])
    play_a_minute(client)
    choose(client, False, ["k1"], usesDailyTime=True)
    assert resting(client, "k1") is None
    play_a_minute(client)
    assert heard() == {"k1": (1, 122)}
    assert resting(client, "k1")["reason"] == "daily_limit"


def test_an_older_database_gets_the_column_and_keeps_its_plays_counted(client):
    with get_db() as conn:
        conn.execute("ALTER TABLE play_sessions DROP COLUMN off_limit_sec")
        conn.execute("INSERT INTO play_sessions (user_id, session_key, card_slug, started_at, last_at, listen_sec) VALUES ('k1', 's', 'a', 0, ?, 90)", (time.time(),))
    db.init_db()
    limit_to_a_minute(client)
    assert resting(client, "k1")["reason"] == "daily_limit"


def test_bad_choices_are_refused(client):
    assert choose(client, False, []).status_code == 400
    for stranger in ("kB", "oA", "nobody"):
        assert choose(client, True, [stranger]).status_code == 404
    assert choose(client, True, ["k2"], who=("k1", "hA")).status_code == 403
    assert client.put("/api/me/listening-for", json={"me": True, "children": []}).status_code == 401
    assert client.get("/api/auth/me", headers=bearer("pA")).json()["user"]["listeningFor"] == {"me": True, "children": [], "usesDailyTime": False}


def test_the_choice_is_per_family_and_per_adult(client):
    choose(client, False, ["k1"])
    beat(client, "pA", "hB", "s2")
    beat(client, "oA", "hA", "s3")
    assert heard() == {"pA": (1, 10), "oA": (1, 10)}


def test_a_childs_own_plays_stay_theirs(client):
    assert client.get("/api/auth/me", headers=bearer("k1")).json()["user"]["listeningFor"] is None
    beat(client, "k1")
    assert heard() == {"k1": (1, 10)}


def test_a_child_who_left_is_dropped(client):
    choose(client, False, ["k1", "k2"])
    user = {"id": "pA", "household_id": "hA", "household_role": "parent"}
    with get_db() as conn:
        conn.execute("DELETE FROM household_members WHERE user_id = 'k1'")
        assert listeners(conn, user) == {"k2": False}
        conn.execute("DELETE FROM household_members WHERE user_id = 'k2'")
        assert listeners(conn, user) == {"pA": True}  # never lost: it falls back to the adult


@pytest.mark.parametrize("value", ["", "nope", "[]", "3", json.dumps({"me": False, "children": "k1"}), json.dumps({"me": False})])
def test_a_damaged_value_means_the_adult(client, value):
    with get_db() as conn:
        conn.execute("INSERT INTO user_prefs (user_id, key, value) VALUES ('pA', 'listening_for:hA', ?)", (value,))
        assert get_listening_for(conn, "pA", "hA") == {"me": True, "children": [], "usesDailyTime": False}
