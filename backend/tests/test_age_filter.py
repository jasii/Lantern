"""Birthdays and the age filter: who may set them, what each access path hides, outgrown books and the saved report.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import datetime as dt
import time

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_cards, ages, archives, auth, db, parental, ratelimit, sharing
from backend import routes_abs, routes_cast, routes_children, routes_households, routes_library, routes_nfc, routes_offline, routes_streams
from backend.db import get_db, hash_secret

TODAY = dt.date(2026, 6, 15)
BORN = "2019-06-15"  # seven today
# slug: age range. For a seven year old "fit" fits, "old*" are outgrown, "big" is too old, "none" has no age.
RANGES = {"fit": "5-8", "old": "2-5", "old2": "3-6", "big": "9+", "none": None}
SLUGS = list(RANGES)


def make_card(slug, age):
    meta = {"Title": f"Book {slug}", "CardID": f"id{slug}"}
    if age:
        meta["AgeRange"] = age
    return {
        "slug": slug,
        "card": meta,
        "archiveName": "",
        "coverUrl": "",
        "tracks": [{"num": n, "title": f"T{n}", "duration": 60, "audioUrl": f"/api/audio/{slug}/{n}"} for n in (1, 2)],
    }


CARDS = [make_card(s, a) for s, a in RANGES.items()]


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("pw"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


def bearer(uid, hid):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'parent', household_id=hid)}"}


@pytest.fixture()
def today(monkeypatch):
    now = [TODAY]
    monkeypatch.setattr(ages, "today", lambda: now[0])
    return now


@pytest.fixture()
def client(tmp_path, monkeypatch, today):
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
        add_user(conn, "pA", "parentA", pin="2222")
        add_user(conn, "kA", "Bo", "kid")
        add_user(conn, "kA2", "Al", "kid")
        add_user(conn, "oB", "ownerB", pin="5555")
        for hid, uid, role in (("hA", "pA", "owner"), ("hA", "kA", "kid"), ("hA", "kA2", "kid"), ("hB", "oB", "owner")):
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))
        conn.execute("UPDATE households SET owner_id = 'pA' WHERE id = 'hA'")
        sharing.share_cards(conn, ["hA", "hB"], SLUGS)
    lib = lambda: [dict(c) for c in CARDS]  # noqa: E731
    for mod in (archives, routes_children, routes_library, routes_offline, routes_streams, routes_abs):
        monkeypatch.setattr(mod, "build_library", lib)
    audio = tmp_path / "a.mp3"
    audio.write_bytes(b"0123456789")
    for mod in (routes_library, routes_abs):
        monkeypatch.setattr(mod, "ensure_audio_extracted", lambda slug, num: (CARDS[0], CARDS[0]["tracks"][0], audio))
    app = FastAPI()
    app.add_exception_handler(parental.RestBlocked, parental.rest_blocked_handler)
    for r in (
        routes_children.router, routes_households.router, routes_library.router, routes_streams.router,
        routes_offline.router, routes_nfc.router, routes_cast.router, routes_abs.router,
    ):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


KID = lambda: bearer("kA", "hA")  # noqa: E731
ADULT = lambda: bearer("pA", "hA")  # noqa: E731


def put_rules(client, body, kid="kA", who=None):
    return client.put(f"/api/household/children/{kid}/rules", json=body, headers=who or ADULT())


def turn_on(client):
    assert put_rules(client, {"birthday": BORN, "ageFilter": True}).status_code == 200


def library(client, headers=None, **params):
    r = client.get("/api/library", params=params, headers=headers or KID())
    assert r.status_code == 200, r.text
    return r.json()


def visible(client, headers=None):
    return sorted(c["slug"] for c in library(client, headers)["cards"])


def beat(client, slug, track=1, position=0.0, duration=60.0, state="playing"):
    body = {
        "session_id": "s1", "card_slug": slug, "card_title": slug, "track_num": track, "track_title": "",
        "position_sec": position, "duration_sec": duration, "state": state,
    }
    return client.post("/api/streams/heartbeat", json=body, headers=KID())


def progress(slug, track=1, position=40.0, finished=0, total=60.0, days_ago=2):
    with get_db() as conn:
        conn.execute(
            "INSERT OR REPLACE INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
            "VALUES ('kA', ?, ?, ?, ?, ?, ?)",
            (slug, track, position, total, finished, time.time() - days_ago * 86400),
        )


def report(client, slugs, device="tablet", headers=None):
    return client.put("/api/offline/saved", json={"deviceId": device, "slugs": slugs}, headers=headers or KID())


def manifest(client):
    r = client.get("/api/offline/manifest", headers=KID())
    assert r.status_code == 200, r.text
    return sorted(c["slug"] for c in r.json()["cards"])


# --- ages ---------------------------------------------------------------------------------------


def test_parse_age_reads_like_the_web_app():
    # The inputs of frontend/src/lib/cards.test.ts.
    for raw in ["3-8", "3 – 8", "3—8", "3 to 8", "Ages 3-8", "3-8 years", "3-8 yrs", "3-8yrs.", "3-8 years old", "3 years to 8 years"]:
        assert ages.parse_age(raw) == (3, 8), raw
    assert ages.parse_age("8+") == (8, float("inf"))
    for raw in ["8 and up", "8 years and up", "8 years+", "8 and older"]:
        assert ages.parse_age(raw) == (8, float("inf")), raw
    assert ages.parse_age("5") == (5, 5)
    for raw in [None, "", "all ages", "8-3", "3-8-9", "toddlers", "years"]:
        assert ages.parse_age(raw) is None, raw


def test_age_on_birthdays_and_leap_days():
    born = dt.date(2019, 6, 15)
    assert [ages.age_on(born, dt.date(2026, 6, d)) for d in (14, 15, 16)] == [6, 7, 7]
    leap = dt.date(2020, 2, 29)
    assert ages.age_on(leap, dt.date(2027, 2, 28)) == 6
    assert ages.age_on(leap, dt.date(2027, 3, 1)) == 7
    assert ages.age_on(leap, dt.date(2028, 2, 29)) == 8
    assert ages.age_on(dt.date(2026, 1, 1), dt.date(2026, 6, 1)) == 0
    assert ages.fits(make_card("x", "0-2"), 0) and not ages.fits(make_card("x", None), 0)


# --- rules --------------------------------------------------------------------------------------


def test_birthday_rules(client):
    assert put_rules(client, {"ageFilter": True}).status_code == 400
    for bad in ("2019-13-01", "yesterday", "2026-06-16", "2000-01-01", 2019):
        assert put_rules(client, {"birthday": bad}).status_code == 400, bad
    out = put_rules(client, {"birthday": BORN, "ageFilter": True}).json()
    assert out["birthday"] == BORN and out["ageFilter"] is True
    # Only the sent fields change.
    out = put_rules(client, {"dailyLimitMinutes": 30}).json()
    assert out["birthday"] == BORN and out["ageFilter"] is True
    out = put_rules(client, {"birthday": None}).json()
    assert out["birthday"] is None and out["ageFilter"] is False


def test_only_the_family_adults_see_a_birthday(client):
    turn_on(client)
    url = "/api/household/children/kA/rules"
    assert client.get(url, headers=ADULT()).json()["birthday"] == BORN
    assert client.get(url, headers=bearer("oB", "hB")).status_code == 404
    assert client.get(url, headers=KID()).status_code == 403
    assert put_rules(client, {"birthday": "2018-01-01"}, who=bearer("oB", "hB")).status_code == 404
    assert put_rules(client, {"birthday": "2018-01-01"}, who=KID()).status_code == 403
    for r in (client.get("/api/library", headers=KID()), client.get("/api/library", headers=ADULT()),
              client.get("/api/household", headers=ADULT()), client.get("/api/offline/manifest", headers=KID())):
        assert r.status_code == 200 and BORN not in r.text and "birthday" not in r.text


def test_columns_survive_the_users_rebuild(client):
    with get_db() as conn:
        parental.init_parental(conn)
        conn.execute("UPDATE users SET birthday = ?, age_filter = 1 WHERE id = 'kA'", (BORN,))
        sql = conn.execute("SELECT sql FROM sqlite_master WHERE name = 'users'").fetchone()["sql"]
        assert "birthday" in sql and "age_filter" in sql
    db.init_db()
    with get_db() as conn:
        assert tuple(conn.execute("SELECT birthday, age_filter FROM users WHERE id = 'kA'").fetchone()) == (BORN, 1)


# --- what the filter hides ----------------------------------------------------------------------


def test_every_path_hides_the_same_books(client):
    turn_on(client)
    assert visible(client) == ["fit"]
    assert manifest(client) == ["fit"]
    for slug in ("old", "big", "none"):
        assert client.get(f"/api/cards/{slug}", headers=KID()).status_code == 404
        assert client.get(f"/api/audio/{slug}/1", headers=KID()).status_code == 404
        assert beat(client, slug).status_code == 404
        assert client.get(f"/api/offline/cards/{slug}", headers=KID()).status_code == 404
        assert client.get(f"/api/items/{slug}", headers=KID()).status_code == 404
        assert client.get(f"/api/abs/stream/{slug}/1", headers=KID()).status_code == 404
        assert client.patch(f"/api/me/progress/{slug}", json={"currentTime": 45}, headers=KID()).status_code == 404
        r = client.post("/api/cast/sessions", json={"slug": slug, "deviceId": "d1"}, headers=KID())
        assert r.status_code in (403, 404)
    assert client.get("/api/audio/fit/1", headers=KID()).status_code == 200
    assert beat(client, "fit").status_code == 200
    with get_db() as conn:
        assert [r[0] for r in conn.execute("SELECT card_slug FROM playback_progress")] == ["fit"]
    assert client.put("/api/nfc/links/card1", json={"slug": "old"}, headers=ADULT()).status_code == 200
    out = client.get("/api/nfc/links", headers=KID()).json()
    assert out["links"] == [] and out["blocked"] == ["card1"]


def test_shelf_and_lock_win_approval_combines_and_unlock_shows_all(client):
    turn_on(client)
    assert client.put("/api/household/children/kA/shelf", json={"slugs": ["big", "none"]}, headers=ADULT()).status_code == 200
    put_rules(client, {"curated": True})
    assert visible(client) == ["big", "none"]
    put_rules(client, {"curated": False, "storyLock": True, "storyLockSlug": "big"})
    assert visible(client) == ["big"]
    put_rules(client, {"storyLock": False, "requireApproval": True})
    with get_db() as conn:
        conn.execute("UPDATE users SET approval_since = 0 WHERE id = 'kA'")
    progress("old")
    report(client, ["old2"])
    # Kept books still need approval, as fitting ones do.
    assert visible(client) == []
    with get_db() as conn:
        for slug in ("fit", "old", "big"):
            parental.approve_card(conn, "hA", slug, "pA")
    assert visible(client) == ["fit", "old"]
    with get_db() as conn:
        user = {"id": "kA", "role": "kid", "household_id": "hA", "parent_unlocked": True}
    assert len(parental.CardFilter(user, all_access=True).apply([dict(c) for c in CARDS])) == len(SLUGS)


def test_a_broken_birthday_hides_everything_and_a_birthday_changes_the_answer(client, today):
    turn_on(client)
    today[0] = dt.date(2028, 6, 14)
    assert visible(client) == ["fit"]
    today[0] = dt.date(2028, 6, 15)  # nine
    assert visible(client) == ["big"]
    with get_db() as conn:
        conn.execute("UPDATE users SET birthday = 'soon' WHERE id = 'kA'")
    progress("old")
    report(client, ["old2"])
    assert visible(client) == []


# --- outgrown books -----------------------------------------------------------------------------


def test_outgrown_books_in_progress_are_kept(client):
    turn_on(client)
    progress("old", position=29.9)
    assert visible(client) == ["fit"]
    progress("old", position=30)
    progress("old2", track=2, position=0)
    progress("big")
    progress("none")
    assert visible(client) == ["fit", "old", "old2"]
    assert manifest(client) == ["fit", "old", "old2"]
    assert client.get("/api/audio/old/1", headers=KID()).status_code == 200
    progress("old", track=2, position=60, finished=1)
    assert visible(client) == ["fit", "old2"]


def test_a_kept_book_plays_to_the_end_then_is_gone(client):
    turn_on(client)
    progress("old")
    assert beat(client, "old", 1, 59).status_code == 200  # end of the first track, marked finished by the server
    assert "old" in visible(client)
    assert client.get("/api/audio/old/2", headers=KID()).status_code == 200
    assert beat(client, "old", 2, 0).status_code == 200
    assert beat(client, "old", 2, 60).status_code == 200  # the finishing save gets through
    assert "old" not in visible(client)
    assert client.get("/api/audio/old/1", headers=KID()).status_code == 404
    assert beat(client, "old", 1, 0).status_code == 404


def test_restarting_a_kept_book_does_not_hide_it(client):
    turn_on(client)
    progress("old")
    assert beat(client, "old", 1, 0).status_code == 200
    assert beat(client, "old", 1, 10).status_code == 200
    assert "old" in visible(client)
    progress("old", position=10)  # barely started, two days ago
    assert "old" not in visible(client)
    progress("big", position=10, days_ago=0)
    assert "big" not in visible(client)


def test_an_audiobookshelf_app_finishing_a_book_drops_it(client):
    turn_on(client)
    progress("old")
    r = client.patch("/api/me/progress/old", json={"currentTime": 120, "duration": 120, "isFinished": True}, headers=KID())
    assert r.status_code == 200
    assert "old" not in visible(client)


def test_saved_books_are_kept_until_the_report_goes_stale(client):
    turn_on(client)
    progress("old", finished=1, track=2, position=60)
    assert report(client, SLUGS).json() == {"ok": True}
    assert visible(client) == ["fit", "old", "old2"]
    assert manifest(client) == ["fit", "old", "old2"]
    with get_db() as conn:
        conn.execute("UPDATE device_saved_books SET updated_at = ?", (time.time() - 61 * 86400,))
    assert visible(client) == ["fit"]


def test_kept_books_are_not_on_the_age_shelf_and_unshared_stay_hidden(client):
    turn_on(client)
    report(client, ["old"])
    out = library(client)
    assert sorted(c["slug"] for c in out["cards"]) == ["fit", "old"]
    assert out["ageShelves"] == [{"childId": "kA", "name": "Bo", "slugs": ["fit"]}]
    with get_db() as conn:
        conn.execute("DELETE FROM household_card_shares WHERE household_id = 'hA' AND card_slug = 'old'")
    assert visible(client) == ["fit"]


def test_age_shelves_for_adults(client):
    assert library(client, ADULT())["ageShelves"] == []
    put_rules(client, {"birthday": BORN})  # the shelf needs no filter
    put_rules(client, {"birthday": "2023-01-01"}, kid="kA2")
    shelves = library(client, ADULT())["ageShelves"]
    assert [(s["name"], sorted(s["slugs"])) for s in shelves] == [("Al", ["old", "old2"]), ("Bo", ["fit"])]
    assert library(client, bearer("oB", "hB"))["ageShelves"] == []
    put_rules(client, {"curated": True})
    assert library(client)["ageShelves"] == []


# --- the saved books report ---------------------------------------------------------------------


def saved_rows(user="kA"):
    with get_db() as conn:
        rows = conn.execute("SELECT device_id, card_slug FROM device_saved_books WHERE user_id = ?", (user,)).fetchall()
    return sorted(tuple(r) for r in rows)


def test_saved_report(client):
    assert report(client, ["old"], device="").status_code == 400
    assert client.put("/api/offline/saved", json={"slugs": []}, headers=KID()).status_code == 400
    assert client.put("/api/offline/saved", json={"deviceId": "d", "slugs": []}).status_code == 401
    report(client, ["old", "old", "nope"])
    report(client, ["fit"], device="phone")
    report(client, ["big"], headers=bearer("kA2", "hA"))
    assert saved_rows() == [("phone", "fit"), ("tablet", "old")]
    report(client, ["old2"])
    assert saved_rows() == [("phone", "fit"), ("tablet", "old2")]
    report(client, [])
    assert saved_rows() == [("phone", "fit")]
    assert saved_rows("kA2") == [("tablet", "big")]
    report(client, ["fit"], device="x" * 150)
    assert ("x" * 100, "fit") in saved_rows()


def test_saved_report_keeps_the_newest_devices(client):
    with get_db() as conn:
        for i in range(25):
            conn.execute("INSERT INTO device_saved_books VALUES ('kA', ?, 'old', ?)", (f"d{i:02d}", time.time() - 100 + i))
    report(client, ["fit"], device="new")
    devices = {d for d, _ in saved_rows()}
    assert len(devices) == 20 and "new" in devices and "d24" in devices and "d05" not in devices


def test_saved_books_go_with_the_user_and_the_card(client):
    report(client, ["old", "fit"])
    with get_db() as conn:
        assert ("device_saved_books", "card_slug") in abs_cards._SLUG_TABLES
        conn.execute("DELETE FROM users WHERE id = 'kA'")
        assert conn.execute("SELECT COUNT(*) FROM device_saved_books").fetchone()[0] == 0
