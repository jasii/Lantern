"""Offline rules, the manifest, sync of offline listening, and chapter tracks.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import time

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import archives, auth, db, parental, ratelimit, sharing
from backend import routes_abs, routes_analytics, routes_auth, routes_children, routes_family, routes_library, routes_offline, routes_streams
from backend.db import get_db, hash_secret

SLUGS = ["a", "b", "c", "d"]


def make_card(s, tracks, chapters=None):
    c = {
        "slug": s,
        "card": {"Title": f"Book {s}", "CardID": f"id{s}"},
        "archiveName": "",
        "coverUrl": f"/cache/{s}/cover.jpg",
        "tracks": [
            {"num": i + 1, "title": f"T{i + 1}", "duration": d, "audioUrl": f"/api/audio/{s}/{i + 1}", "bytes": 1000 * (i + 1)}
            for i, d in enumerate(tracks)
        ],
    }
    if chapters:
        c["chapters"] = chapters
    return c


CHAPTERS = [{"title": "One", "start": 0, "end": 100}, {"title": "Two", "start": 100, "end": 250}, {"title": "Three", "start": 250, "end": 400}]
CARDS = [make_card("a", [60, 60]), make_card("b", [60]), make_card("c", [400], CHAPTERS), make_card("d", [60])]


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("pw"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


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
        add_user(conn, "root", "root", "admin", "9999", server_admin=True)
        for hid in ("hA", "hB"):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, 'root', 0)", (hid, hid))
        add_user(conn, "oA", "ownerA", pin="1111")
        add_user(conn, "pA", "parentA", pin="2222")
        add_user(conn, "kA", "Bo", "kid")
        add_user(conn, "kA2", "Al", "kid")
        add_user(conn, "oB", "ownerB", pin="5555")
        add_user(conn, "kB", "kidB", "kid")
        for hid, uid, role in (
            ("hA", "oA", "owner"), ("hA", "pA", "parent"), ("hA", "kA", "kid"), ("hA", "kA2", "kid"),
            ("hB", "oB", "owner"), ("hB", "kB", "kid"),
        ):
            join(conn, hid, uid, role)
        conn.execute("UPDATE households SET owner_id = 'oA' WHERE id = 'hA'")
        conn.execute("UPDATE households SET owner_id = 'oB' WHERE id = 'hB'")
        # Both households have been given every card; sharing itself is tested in test_sharing.py.
        sharing.share_cards(conn, ["hA", "hB"], SLUGS)
    lib = lambda: [dict(c) for c in CARDS]  # noqa: E731
    monkeypatch.setattr(archives, "_scanned", None)
    for mod in (archives, routes_offline, routes_children, routes_library, routes_streams, routes_abs):
        monkeypatch.setattr(mod, "build_library", lib)
    audio = tmp_path / "a.mp3"
    audio.write_bytes(b"0123456789")
    monkeypatch.setattr(routes_library, "ensure_audio_extracted", lambda slug, num: (CARDS[0], CARDS[0]["tracks"][0], audio))
    app = FastAPI()
    for r in (
        routes_auth.router, routes_family.router, routes_children.router, routes_library.router,
        routes_streams.router, routes_analytics.router, routes_abs.router, routes_offline.router,
    ):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


@pytest.fixture()
def KID(client):
    return bearer("kA", "hA")


def put_rules(client, kid, body, who=("pA", "hA")):
    return client.put(f"/api/household/children/{kid}/rules", json=body, headers=bearer(*who))


def put_shelf(client, kid, slugs, who=("pA", "hA")):
    r = client.put(f"/api/household/children/{kid}/shelf", json={"slugs": slugs}, headers=bearer(*who))
    assert r.status_code == 200, r.text
    return r.json()["slugs"]


def library(client, headers, **params):
    r = client.get("/api/library", params=params, headers=headers)
    assert r.status_code == 200, r.text
    return [c["slug"] for c in r.json()["cards"]]


def put_rules(client, kid, body, who=("pA", "hA")):
    return client.put(f"/api/household/children/{kid}/rules", json=body, headers=bearer(*who))


def manifest(client, headers, **kw):
    r = client.get("/api/offline/manifest", headers={**headers, **kw.get("extra", {})})
    assert r.status_code == 200, r.text
    return r.json()


def slugs_of(m):
    return [c["slug"] for c in m["cards"]]


def ev(i, slug="a", track=1, position=30, seconds=30, ended=None, length=None):
    ended = ended if ended is not None else time.time() - 60
    return {"id": i, "slug": slug, "track": track, "position": position, "seconds": seconds, "startedAt": ended - (length or seconds), "endedAt": ended}


def sync(client, headers, events, **kw):
    return client.post("/api/offline/sync", json={"deviceId": "dev1", "events": events}, headers=headers)


KID = lambda: bearer("kA", "hA")  # noqa: E731
PARENT = lambda: bearer("pA", "hA")  # noqa: E731
OTHER_KID = lambda: bearer("kB", "hB")  # noqa: E731


# --- rules ----------------------------------------------------------------------------------


def test_rules_default_and_update(client):
    r = client.get("/api/household/children/kA/rules", headers=PARENT()).json()
    assert r["offline"] == "all" and r["offlineCards"] == []
    assert put_rules(client, "kA", {"curated": True}).json()["offline"] == "shelf"
    r = put_rules(client, "kA", {"offline": "picked", "offlineCards": ["b", "a"]}).json()
    assert r["offline"] == "picked" and r["offlineCards"] == ["a", "b"]
    # Partial PUT keeps the picks.
    assert put_rules(client, "kA", {"dailyLimitMinutes": 30}).json()["offlineCards"] == ["a", "b"]
    assert put_rules(client, "kA", {"offline": "nope"}).status_code == 400
    assert put_rules(client, "kA", {"offlineCards": ["zzz"]}).status_code == 400
    # Another household's parent cannot reach the child.
    assert put_rules(client, "kA", {"offline": "off"}, who=("oB", "hB")).status_code == 404


# --- manifest -------------------------------------------------------------------------------


def test_manifest_adult_gets_everything_shared(client):
    m = manifest(client, PARENT())
    assert slugs_of(m) == SLUGS
    assert m["validUntil"] > m["generatedAt"] + 6 * 86400
    a = m["cards"][0]
    assert a["cardId"] == "ida" and a["title"] == "Book a" and a["sizeBytes"] == 3000
    assert a["tracks"][0] == {"n": 1, "title": "T1", "url": "/api/audio/a/1", "duration": 60.0, "startSec": None, "endSec": None, "sizeBytes": 1000}
    assert m["rules"]["restricted"] is False and m["rules"]["remainingTodaySeconds"] is None


def test_manifest_unshared_card_excluded(client):
    with get_db() as conn:
        sharing.unshare_cards(conn, ["hA"], ["d"])
    assert slugs_of(manifest(client, PARENT())) == ["a", "b", "c"]
    assert client.get("/api/offline/cards/d", headers=PARENT()).status_code == 404
    assert "d" in slugs_of(manifest(client, OTHER_KID()))


def test_manifest_child_modes(client):
    assert slugs_of(manifest(client, KID())) == SLUGS  # default for a child who is not curated: all
    put_rules(client, "kA", {"offline": "off"})
    assert manifest(client, KID())["cards"] == []
    assert client.get("/api/offline/cards/a", headers=KID()).status_code == 404
    put_rules(client, "kA", {"offline": "picked", "offlineCards": ["b", "d"]})
    assert slugs_of(manifest(client, KID())) == ["b", "d"]
    assert client.get("/api/offline/cards/b", headers=KID()).status_code == 200
    assert client.get("/api/offline/cards/a", headers=KID()).status_code == 404
    put_rules(client, "kA", {"offline": "all"})
    assert slugs_of(manifest(client, KID())) == SLUGS


def test_manifest_curated_shelf_and_story_lock(client):
    client.put("/api/household/children/kA/shelf", json={"slugs": ["c", "a"]}, headers=PARENT())
    put_rules(client, "kA", {"curated": True})
    assert manifest(client, KID())["offline"]["mode"] == "shelf"
    assert slugs_of(manifest(client, KID())) == ["c", "a"]
    put_rules(client, "kA", {"offline": "all"})  # never beyond what they may play
    assert slugs_of(manifest(client, KID())) == ["c", "a"]
    put_rules(client, "kA", {"offline": "picked", "offlineCards": ["a", "b"]})
    assert slugs_of(manifest(client, KID())) == ["a"]
    put_rules(client, "kA", {"storyLock": True, "storyLockSlug": "c", "offline": "all"})
    m = manifest(client, KID())
    assert slugs_of(m) == ["c"]
    assert m["rules"]["storyLock"] is True and m["rules"]["storyLockSlug"] == "c" and m["rules"]["curated"] is True


def test_manifest_rules_remaining_today(client):
    put_rules(client, "kA", {"dailyLimitMinutes": 10, "quietStart": "20:00", "quietEnd": "07:00"})
    assert sync(client, KID(), [ev("e1", slug="c", seconds=120)]).json()["accepted"] == 1
    rules = manifest(client, KID())["rules"]
    assert rules["dailyLimitMinutes"] == 10 and rules["quietStart"] == "20:00"
    assert rules["restricted"] is True
    assert rules["remainingTodaySeconds"] == 480
    assert "utcOffsetMinutes" in rules and "serverTime" in rules


def test_manifest_chapter_mode(client):
    m = manifest(client, PARENT())
    assert [len(c["tracks"]) for c in m["cards"]] == [2, 1, 1, 1]
    m = manifest(client, PARENT(), extra={"X-Lantern-Features": "chapters"})
    c = next(c for c in m["cards"] if c["slug"] == "c")
    assert [(t["n"], t["title"], t["startSec"], t["endSec"], t["duration"]) for t in c["tracks"]] == [
        (1, "One", 0, 100, 100), (2, "Two", 100, 250, 150), (3, "Three", 250, 400, 150)
    ]
    assert {t["url"] for t in c["tracks"]} == {"/api/audio/c/1"} and len(c["files"]) == 1


# --- sync -----------------------------------------------------------------------------------


def test_sync_idempotent(client):
    batch = [ev("e1", seconds=30), ev("e2", slug="b", seconds=20, ended=time.time() - 600)]
    r = sync(client, KID(), batch).json()
    assert (r["accepted"], r["duplicates"], r["rejected"]) == (2, 0, [])
    r = sync(client, KID(), batch).json()
    assert (r["accepted"], r["duplicates"]) == (0, 2)
    with get_db() as conn:
        row = conn.execute("SELECT total_listen_sec FROM listening_stats WHERE user_id = 'kA' AND card_slug = 'a'").fetchone()
        assert row["total_listen_sec"] == 30
    # The same event id from another user is separate.
    assert sync(client, PARENT(), [ev("e1")]).json()["accepted"] == 1


def test_sync_refuses_a_position_no_recording_has(client):
    r = sync(client, KID(), [ev("far", position=1e12), ev("fine")]).json()
    assert r["accepted"] == 1 and [x["reason"] for x in r["rejected"]] == ["bad_event"]


def test_sync_validation(client):
    now = time.time()
    events = [
        ev("f1", ended=now + 3600),  # future
        ev("f2", seconds=100, length=10),  # more listening than elapsed time
        ev("f3", seconds=90),  # track is 60s
        ev("f4", slug="nope"),
        ev("f5", track=9),
        {**ev("f6"), "endedAt": now - 400, "startedAt": now - 300},  # ends before it starts
        ev("f7", ended=now - 200 * 86400),
        ev("ok"),
    ]
    r = sync(client, KID(), events).json()
    reasons = {x["id"]: x["reason"] for x in r["rejected"]}
    assert reasons == {
        "f1": "future", "f2": "too_long", "f3": "longer_than_track", "f4": "unknown_card",
        "f5": "bad_track", "f6": "bad_time", "f7": "too_old",
    }
    assert r["accepted"] == 1
    # A card another household has is unknown to this one.
    with get_db() as conn:
        sharing.unshare_cards(conn, ["hB"], ["a"])
    assert sync(client, OTHER_KID(), [ev("x1")]).json()["rejected"][0]["reason"] == "unknown_card"
    big = [ev(f"b{i}") for i in range(501)]
    assert sync(client, KID(), big).status_code == 400


def test_sync_counts_on_the_event_date(client):
    import datetime as dt

    yesterday = (dt.datetime.now() - dt.timedelta(days=1)).replace(hour=12, minute=0, second=0).timestamp()
    put_rules(client, "kA", {"dailyLimitMinutes": 10})
    assert sync(client, KID(), [ev("y1", slug="c", seconds=300, ended=yesterday)]).json()["accepted"] == 1
    rules = manifest(client, KID())["rules"]
    assert rules["listenedTodaySeconds"] == 0 and rules["remainingTodaySeconds"] == 600
    with get_db() as conn:
        row = conn.execute("SELECT last_at, listen_sec FROM play_sessions WHERE user_id = 'kA'").fetchone()
        assert abs(row["last_at"] - yesterday) < 1 and row["listen_sec"] == 300
    assert sync(client, KID(), [ev("t1", slug="c", seconds=120)]).json()["accepted"] == 1
    assert manifest(client, KID())["rules"]["remainingTodaySeconds"] == 480


def test_sync_latest_progress_wins(client):
    now = time.time()
    sync(client, KID(), [ev("p2", position=40, ended=now - 100)])
    sync(client, KID(), [ev("p1", position=10, ended=now - 500)])  # older, arrives later
    lib = client.get("/api/library", headers=KID()).json()["cards"]
    prog = next(c for c in lib if c["slug"] == "a")["progress"]
    assert prog["position_sec"] == 40
    # A heartbeat after the offline listening wins over it.
    sync(client, KID(), [ev("p3", position=50, ended=now - 10)])
    prog = next(c for c in client.get("/api/library", headers=KID()).json()["cards"] if c["slug"] == "a")["progress"]
    assert prog["position_sec"] == 50


# --- chapter tracks -------------------------------------------------------------------------

CH = {"X-Lantern-Features": "chapters"}


def lib_card(client, headers, slug, **kw):
    r = client.get("/api/library", headers={**headers, **kw.get("extra", {})})
    return next(c for c in r.json()["cards"] if c["slug"] == slug)


def beat(client, headers, track, pos, dur):
    r = client.post(
        "/api/streams/heartbeat",
        json={"session_id": "s1", "card_slug": "c", "track_num": track, "position_sec": pos, "duration_sec": dur, "state": "paused"},
        headers=headers,
    )
    assert r.status_code == 200, r.text


def test_chapter_mode_track_list(client):
    old = lib_card(client, PARENT(), "c")
    assert len(old["tracks"]) == 1 and "chapterTracks" not in old
    new = lib_card(client, PARENT(), "c", extra=CH)
    assert [(t["num"], t["startSec"], t["endSec"], t["duration"]) for t in new["tracks"]] == [(1, 0, 100, 100), (2, 100, 250, 150), (3, 250, 400, 150)]
    assert {t["audioUrl"] for t in new["tracks"]} == {"/api/audio/c/1"} and new["chapterTracks"] is True
    assert new["totalDuration"] == 400
    # Cards without chapters are untouched.
    assert len(lib_card(client, PARENT(), "a", extra=CH)["tracks"]) == 2
    assert len(client.get("/api/library?chapters=1", headers=PARENT()).json()["cards"][2]["tracks"]) == 3
    assert len(client.get("/api/cards/c", headers={**PARENT(), **CH}).json()["card"]["tracks"]) == 3
    assert len(client.get("/api/cards/c", headers=PARENT()).json()["card"]["tracks"]) == 1


def test_chapter_progress_round_trip_with_old_client(client):
    # New client: chapter 2, 20s in -> stored as file position 120.
    beat(client, {**PARENT(), **CH}, 2, 20, 150)
    old = lib_card(client, PARENT(), "c")["progress"]
    assert (old["track_num"], old["position_sec"], old["total_sec"]) == (1, 120, 400)
    new = lib_card(client, PARENT(), "c", extra=CH)["progress"]
    assert (new["track_num"], new["position_sec"], new["total_sec"]) == (2, 20, 150)
    # Old client moves to 300s in the file: the new client sees chapter 3, 50s in.
    beat(client, PARENT(), 1, 300, 400)
    new = lib_card(client, PARENT(), "c", extra=CH)["progress"]
    assert (new["track_num"], new["position_sec"]) == (3, 50)
    assert lib_card(client, PARENT(), "c")["progress"]["position_sec"] == 300


def test_chapter_sync_converts_and_validates(client):
    r = client.post(
        "/api/offline/sync",
        json={"deviceId": "d", "events": [ev("c1", slug="c", track=2, position=30, seconds=30), ev("c2", slug="c", track=2, position=10, seconds=200, length=200)]},
        headers={**PARENT(), **CH},
    ).json()
    assert r["accepted"] == 1 and r["rejected"] == [{"id": "c2", "reason": "longer_than_track"}]
    old = lib_card(client, PARENT(), "c")["progress"]
    assert (old["track_num"], old["position_sec"]) == (1, 130)
    # Without the feature header, track 2 does not exist on this single-file card.
    r = sync(client, PARENT(), [ev("c3", slug="c", track=2)]).json()
    assert r["rejected"][0]["reason"] == "bad_track"


# --- review fixes ---------------------------------------------------------------------------


def test_sync_rejects_non_finite_and_overlap(client):
    now = time.time()
    # JSON has no infinity; the server sees it as a number it cannot use.
    r = client.post("/api/offline/sync", content='{"deviceId":"d","events":[{"id":"n1","slug":"a","track":1,"position":1,"seconds":1e999,"startedAt":1,"endedAt":2}]}', headers={**KID(), "Content-Type": "application/json"})
    assert r.status_code in (200, 422)
    if r.status_code == 200:
        assert r.json()["rejected"][0]["reason"] in ("bad_event", "bad_time", "too_old")
    first = ev("o1", slug="c", seconds=60, ended=now - 100)
    assert sync(client, KID(), [first]).json()["accepted"] == 1
    # Covers part of the same time on the same device.
    r = sync(client, KID(), [ev("o2", slug="c", seconds=60, ended=now - 130)]).json()
    assert r["rejected"] == [{"id": "o2", "reason": "overlap"}]
    # Same time on another device is separate.
    r = client.post("/api/offline/sync", json={"deviceId": "dev2", "events": [ev("o3", slug="c", seconds=60, ended=now - 130)]}, headers=KID()).json()
    assert r["accepted"] == 1


def test_sync_groups_chunks_into_one_play(client):
    now = time.time()
    chunks = [ev(f"g{i}", slug="c", seconds=60, ended=now - 3000 + i * 200) for i in range(3)]
    assert sync(client, KID(), chunks).json()["accepted"] == 3
    with get_db() as conn:
        rows = conn.execute("SELECT listen_sec FROM play_sessions WHERE user_id = 'kA'").fetchall()
        assert [r["listen_sec"] for r in rows] == [180]
        assert conn.execute("SELECT play_count, total_listen_sec FROM listening_stats WHERE user_id = 'kA' AND card_slug = 'c'").fetchone()["play_count"] == 1
    # A long gap is a new play.
    assert sync(client, KID(), [ev("g9", slug="c", seconds=30, ended=now - 10)]).json()["accepted"] == 1
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM play_sessions WHERE user_id = 'kA'").fetchone()["n"] == 2


def test_sync_keeps_hide_from_continue(client):
    now = time.time()
    sync(client, KID(), [ev("h1", ended=now - 500)])
    with get_db() as conn:
        conn.execute("UPDATE playback_progress SET hide_from_continue = 1 WHERE user_id = 'kA'")
    sync(client, KID(), [ev("h2", position=50, ended=now - 100)])
    with get_db() as conn:
        row = conn.execute("SELECT hide_from_continue, position_sec FROM playback_progress WHERE user_id = 'kA'").fetchone()
        assert (row["hide_from_continue"], row["position_sec"]) == (1, 50)


def test_sync_accepts_cards_after_rules_change(client):
    put_rules(client, "kA", {"storyLock": True, "storyLockSlug": "c"})
    assert sync(client, KID(), [ev("l1", slug="a")]).json()["accepted"] == 1


def test_chapter_heartbeat_unknown_chapter(client):
    r = client.post(
        "/api/streams/heartbeat",
        json={"session_id": "s9", "card_slug": "c", "track_num": 9, "position_sec": 1, "duration_sec": 10, "state": "paused"},
        headers={**PARENT(), **CH},
    )
    assert r.status_code == 400
    # Position past the end of a chapter is held inside it.
    beat(client, {**PARENT(), **CH}, 1, 999, 100)
    assert lib_card(client, PARENT(), "c")["progress"]["position_sec"] == 100
