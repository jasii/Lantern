"""Child rules: curated shelf, story lock, parent-unlocked browsing, and household-scoped digest/analytics.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import time

import pytest
from fastapi import FastAPI, HTTPException
from fastapi.testclient import TestClient

from backend import archives, auth, db, parental, ratelimit, sharing
from backend import routes_abs, routes_analytics, routes_auth, routes_children, routes_family, routes_library, routes_streams
from backend.db import get_db, hash_secret

SLUGS = ["a", "b", "c", "d"]
CARDS = [
    {
        "slug": s,
        "card": {"Title": f"Book {s}"},
        "archiveName": "",
        "coverUrl": "",
        "tracks": [{"num": 1, "title": "One", "duration": 60}],
    }
    for s in SLUGS
]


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
    for mod in (archives, routes_children, routes_library, routes_streams, routes_abs):
        monkeypatch.setattr(mod, "build_library", lib)
    audio = tmp_path / "a.mp3"
    audio.write_bytes(b"0123456789")
    monkeypatch.setattr(routes_library, "ensure_audio_extracted", lambda slug, num: (CARDS[0], CARDS[0]["tracks"][0], audio))
    monkeypatch.setattr(routes_abs, "ensure_audio_extracted", lambda slug, num: (CARDS[0], CARDS[0]["tracks"][0], audio))
    app = FastAPI()
    app.add_exception_handler(parental.RestBlocked, parental.rest_blocked_handler)
    for r in (
        routes_auth.router, routes_family.router, routes_children.router, routes_library.router,
        routes_streams.router, routes_analytics.router, routes_abs.router,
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


# --- migration ----------------------------------------------------------------------------------


def test_migration_is_idempotent(client):
    with get_db() as conn:
        parental.init_parental(conn)
        parental.init_parental(conn)
        cols = {c["name"] for c in conn.execute("PRAGMA table_info(users)")}
        assert {"story_lock", "story_lock_slug", "curated"} <= cols
        assert conn.execute("SELECT story_lock, curated FROM users WHERE id = 'kA'").fetchone()["curated"] == 0
        assert conn.execute("SELECT 1 FROM sqlite_master WHERE name = 'child_shelf'").fetchone()


def test_shelf_goes_with_the_child(client):
    put_shelf(client, "kA", ["a", "b"])
    with get_db() as conn:
        conn.execute("DELETE FROM users WHERE id = 'kA'")
        assert conn.execute("SELECT COUNT(*) AS n FROM child_shelf").fetchone()["n"] == 0


# --- curated shelf ------------------------------------------------------------------------------


def test_curated_library_in_shelf_order(client, KID):
    assert library(client, KID) == ["a", "b", "c", "d"]
    put_shelf(client, "kA", ["c", "a"])
    # The shelf alone does nothing until curated is on.
    assert library(client, KID) == ["a", "b", "c", "d"]
    assert put_rules(client, "kA", {"curated": True}).json()["curated"] is True
    assert library(client, KID) == ["c", "a"]
    # Shelf order wins over the requested sort.
    assert library(client, KID, sort="recent") == ["c", "a"]
    assert library(client, KID, sort="title") == ["c", "a"]
    # Parents and the other child are not limited.
    assert library(client, bearer("pA", "hA")) == ["a", "b", "c", "d"]
    assert library(client, bearer("kA2", "hA")) == ["a", "b", "c", "d"]


def test_curated_search_and_card_detail(client, KID):
    put_shelf(client, "kA", ["c", "a"])
    put_rules(client, "kA", {"curated": True})
    assert library(client, KID, q="book") == ["c", "a"]
    assert library(client, KID, q="Book b") == []
    assert client.get("/api/cards/a", headers=KID).status_code == 200
    r = client.get("/api/cards/b", headers=KID)
    assert r.status_code == 403 and r.json()["detail"] == "Not on your shelf"
    assert client.post("/api/library/b/up-next", headers=KID).status_code == 403
    assert client.post("/api/library/a/up-next", headers=KID).status_code == 200


def test_curated_stream_refused_with_clear_detail(client, KID):
    put_shelf(client, "kA", ["a"])
    put_rules(client, "kA", {"curated": True})
    assert client.get("/api/audio/a/1", headers=KID).status_code == 200
    r = client.get("/api/audio/b/1", headers=KID)
    assert r.status_code == 403 and r.json()["detail"] == "Not on your shelf"
    r = client.get("/api/abs/stream/b/1", headers=KID)
    assert r.status_code == 403 and r.json()["detail"] == "Not on your shelf"
    assert client.get("/api/abs/stream/a/1", headers=KID).status_code == 200
    # An unknown book is just missing.
    assert client.get("/api/audio/zzz/1", headers=KID).status_code == 404


def test_curated_abs_routes(client, KID):
    put_shelf(client, "kA", ["d", "b"])
    put_rules(client, "kA", {"curated": True})
    items = client.get("/api/libraries/main/items", headers=KID).json()["results"]
    assert {i["id"] for i in items} == {"d", "b"}
    assert client.get("/api/items/a", headers=KID).status_code == 403
    assert client.get("/api/items/b", headers=KID).status_code == 200
    play = client.post("/api/items/a/play", json={}, headers=KID)
    assert play.status_code == 403
    found = client.get("/api/libraries/main/search", params={"q": "book"}, headers=KID).json()
    assert {b["libraryItem"]["id"] for b in found["book"]} == {"d", "b"}


def test_heartbeat_only_for_allowed_books(client, KID):
    put_shelf(client, "kA", ["a"])
    put_rules(client, "kA", {"curated": True})
    beat = lambda slug: client.post(  # noqa: E731
        "/api/streams/heartbeat", json={"session_id": "s1", "card_slug": slug, "state": "paused"}, headers=KID
    )
    assert beat("a").status_code == 200
    assert beat("b").status_code == 403


# --- story lock ---------------------------------------------------------------------------------


def test_story_lock(client, KID):
    put_shelf(client, "kA", ["a", "b"])
    out = put_rules(client, "kA", {"curated": True, "storyLock": True, "storyLockSlug": "b"}).json()
    assert out["storyLock"] is True and out["storyLockSlug"] == "b"
    # The lock wins over the shelf.
    assert library(client, KID) == ["b"]
    assert client.get("/api/audio/b/1", headers=KID).status_code == 200
    r = client.get("/api/audio/a/1", headers=KID)
    assert r.status_code == 403 and r.json()["detail"] == "Locked to one audiobook"
    assert client.get("/api/items/a", headers=KID).status_code == 403
    assert client.post(
        "/api/streams/heartbeat", json={"session_id": "s", "card_slug": "a", "state": "paused"}, headers=KID
    ).status_code == 403
    # Unlocking brings the shelf back.
    out = put_rules(client, "kA", {"storyLock": False}).json()
    assert out["storyLock"] is False and out["storyLockSlug"] is None
    assert library(client, KID) == ["a", "b"]


def test_story_lock_needs_a_known_book(client):
    assert put_rules(client, "kA", {"storyLock": True}).status_code == 400
    assert put_rules(client, "kA", {"storyLock": True, "storyLockSlug": "nope"}).status_code == 400
    assert put_rules(client, "kA", {"storyLock": True, "storyLockSlug": "c"}).status_code == 200
    # Changing only the book keeps the lock on.
    out = put_rules(client, "kA", {"storyLockSlug": "d"}).json()
    assert out["storyLock"] is True and out["storyLockSlug"] == "d"


def test_lock_current_uses_last_played(client, KID):
    r = client.post("/api/household/children/kA/lock-current", headers=bearer("pA", "hA"))
    assert r.status_code == 409
    now = time.time()
    with get_db() as conn:
        for slug, ts in (("a", now - 100), ("c", now - 10), ("gone", now)):
            conn.execute(
                "INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                "VALUES ('kA', ?, 1, 5, 60, 0, ?)",
                (slug, ts),
            )
    r = client.post("/api/household/children/kA/lock-current", headers=bearer("pA", "hA"))
    assert r.status_code == 200
    assert r.json()["storyLock"] is True and r.json()["storyLockSlug"] == "c"
    assert library(client, KID) == ["c"]


# --- approvals still apply when nothing else does ----------------------------------------------


def test_approval_rule_unchanged_without_lock_or_shelf(client, KID):
    with get_db() as conn:
        conn.execute("INSERT INTO card_first_seen (card_slug, first_seen) VALUES ('a', 1), ('b', 1), ('c', 1), ('d', 9999999999)")
    assert put_rules(client, "kA", {"requireApproval": True}).json()["requireApproval"] is True
    assert library(client, KID) == ["a", "b", "c"]
    r = client.get("/api/audio/d/1", headers=KID)
    assert r.status_code == 404


# --- one book at a time (from a parent's library cards) ------------------------------------------


def curated_shelves(client, who=("pA", "hA")):
    r = client.get("/api/household/children/curated-shelves", headers=bearer(*who))
    assert r.status_code == 200, r.text
    return r.json()["children"]


def add_one(client, kid, slug, who=("pA", "hA")):
    return client.post(f"/api/household/children/{kid}/shelf", json={"slug": slug}, headers=bearer(*who))


def remove_one(client, kid, slug, who=("pA", "hA")):
    return client.delete(f"/api/household/children/{kid}/shelf/{slug}", headers=bearer(*who))


def test_curated_shelves_lists_only_curated_children_in_member_order(client):
    assert curated_shelves(client) == []
    put_shelf(client, "kA", ["c", "a"])
    put_rules(client, "kA", {"curated": True})
    assert curated_shelves(client) == [
        {"id": "kA", "username": "Bo", "avatar": None, "color": None, "avatarUrl": None, "slugs": ["c", "a"]}
    ]
    put_rules(client, "kA2", {"curated": True})
    put_rules(client, "kB", {"curated": True}, who=("oB", "hB"))
    listed = curated_shelves(client)
    assert [(c["username"], c["slugs"]) for c in listed] == [("Al", []), ("Bo", ["c", "a"])]
    assert [c["id"] for c in curated_shelves(client, ("oB", "hB"))] == ["kB"]


def test_add_and_remove_one_book(client):
    assert add_one(client, "kA", "b").json() == {"slugs": ["b"]}
    assert add_one(client, "kA", "d").json() == {"slugs": ["b", "d"]}
    assert add_one(client, "kA", "b").json() == {"slugs": ["b", "d"]}
    assert add_one(client, "kA", "a").json() == {"slugs": ["b", "d", "a"]}
    assert remove_one(client, "kA", "d").json() == {"slugs": ["b", "a"]}
    assert remove_one(client, "kA", "d").json() == {"slugs": ["b", "a"]}
    assert remove_one(client, "kA", "b").json() == {"slugs": ["a"]}
    # A gap left by a removal must not put the new book ahead of an older one.
    assert add_one(client, "kA", "c").json() == {"slugs": ["a", "c"]}
    r = client.get("/api/household/children/kA/shelf", headers=bearer("pA", "hA"))
    assert r.json() == {"slugs": ["a", "c"]}


def test_add_unknown_card_is_not_found_but_a_gone_one_can_be_removed(client):
    r = add_one(client, "kA", "nope")
    assert r.status_code == 404 and r.json()["detail"] == "Card not found"
    with get_db() as conn:
        parental.add_to_shelf(conn, "kA", "gone")
    assert remove_one(client, "kA", "gone").json() == {"slugs": []}


def test_one_book_routes_refuse_children_and_other_households(client, KID):
    assert client.get("/api/household/children/curated-shelves", headers=KID).status_code == 403
    assert client.post("/api/household/children/kA/shelf", json={"slug": "a"}, headers=KID).status_code == 403
    assert client.delete("/api/household/children/kA/shelf/a", headers=KID).status_code == 403
    for kid in ("kB", "pA", "nobody"):
        assert add_one(client, kid, "a").status_code == 404
        assert remove_one(client, kid, "a").status_code == 404


def test_adding_and_removing_changes_the_childs_library(client, KID):
    put_rules(client, "kA", {"curated": True})
    seen = client.get("/api/library", headers=KID)
    assert seen.json()["cards"] == []
    add_one(client, "kA", "c")
    add_one(client, "kA", "a")
    # The saved copy is out of date, so the server does not answer "not modified".
    fresh = client.get("/api/library", headers={**KID, "If-None-Match": seen.headers["etag"]})
    assert fresh.status_code == 200
    assert [c["slug"] for c in fresh.json()["cards"]] == ["c", "a"]
    remove_one(client, "kA", "c")
    assert library(client, KID) == ["a"]
    assert client.get("/api/cards/c", headers=KID).status_code == 403


# --- parent-unlocked session ---------------------------------------------------------------------


def test_parent_unlocked_session_browses_all_only_on_request(client, KID):
    put_shelf(client, "kA", ["c"])
    put_rules(client, "kA", {"curated": True})
    # Not unlocked: ?all=1 is ignored.
    assert library(client, KID, all=1) == ["c"]
    assert client.get("/api/audio/a/1", params={"all": 1}, headers=KID).status_code == 403
    assert client.post("/api/household/children/me/shelf", json={"slug": "a"}, headers=KID).status_code == 403

    assert client.post("/api/auth/parent-unlock", json={"pin": "1111"}, headers=KID).json() == {"unlocked": True}
    me = client.get("/api/auth/me", headers=KID).json()["user"]
    assert me["parentUnlocked"] is True
    assert me["childRules"] == {"storyLock": False, "storyLockSlug": None, "curated": True, "castMode": "off"}
    # The normal view stays curated; only ?all=1 shows everything.
    assert library(client, KID) == ["c"]
    cards = client.get("/api/library", params={"all": 1}, headers=KID).json()["cards"]
    assert [c["slug"] for c in cards] == ["a", "b", "c", "d"]
    assert {c["slug"]: c["onShelf"] for c in cards} == {"a": False, "b": False, "c": True, "d": False}
    assert client.get("/api/cards/b", params={"all": 1}, headers=KID).status_code == 200
    assert client.get("/api/cards/b", headers=KID).status_code == 403
    assert client.get("/api/audio/b/1", params={"all": 1}, headers=KID).status_code == 200
    assert client.get("/api/audio/b/1", headers=KID).status_code == 403

    # Add to the child's own shelf: appended, idempotent.
    r = client.post("/api/household/children/me/shelf", json={"slug": "a"}, headers=KID)
    assert r.status_code == 200 and r.json() == {"slugs": ["c", "a"]}
    assert client.post("/api/household/children/me/shelf", json={"slug": "c"}, headers=KID).json() == {"slugs": ["c", "a"]}
    assert client.post("/api/household/children/me/shelf", json={"slug": "nope"}, headers=KID).status_code == 404
    assert library(client, KID) == ["c", "a"]

    # Ending the unlock closes it without locking the child out.
    assert client.post("/api/auth/end-unlock", headers=KID).json() == {"parentUnlocked": False}
    me = client.get("/api/auth/me", headers=KID).json()["user"]
    assert me["parentUnlocked"] is False and not me.get("locked")
    assert library(client, KID, all=1) == ["c", "a"]

    # Locking again ends the unlock.
    assert client.post("/api/auth/parent-unlock", json={"pin": "1111"}, headers=KID).status_code == 200
    assert client.post("/api/auth/lock", headers=KID).status_code == 200
    assert client.get("/api/auth/me", headers=KID).json()["user"]["parentUnlocked"] is False
    assert library(client, KID, all=1) == ["c", "a"]


def test_unlock_by_another_household_does_not_open_the_shelf(client, KID):
    put_rules(client, "kA", {"curated": True})
    assert client.post("/api/auth/parent-unlock", json={"pin": "5555"}, headers=KID).status_code == 403
    assert library(client, KID, all=1) == []


def test_adults_cannot_use_the_child_shelf_route(client):
    r = client.post("/api/household/children/me/shelf", json={"slug": "a"}, headers=bearer("pA", "hA"))
    assert r.status_code == 403


# --- rules endpoints ----------------------------------------------------------------------------


def test_rules_shape_and_updates(client):
    r = client.get("/api/household/children/kA/rules", headers=bearer("oA", "hA"))
    assert r.status_code == 200
    assert r.json() == {
        "pin": False, "hasAppPassword": False, "dailyLimitMinutes": None, "quietStart": None, "quietEnd": None, "requireApproval": False,
        "storyLock": False, "storyLockSlug": None, "curated": False, "avatar": None, "color": None, "avatarUrl": None,
        "birthday": None, "ageFilter": False,
        "offline": "all", "offlineCards": [], "castMode": "off", "castDevices": [],
        "recap": True, "recapAvailable": False,
    }
    out = put_rules(
        client, "kA",
        {"pin": "4321", "dailyLimitMinutes": 90, "quietStart": "19:30", "quietEnd": "7:00", "avatar": "fox", "color": "#7c3aed"},
    ).json()
    assert out["pin"] is True and out["dailyLimitMinutes"] == 90
    assert out["quietStart"] == "19:30" and out["quietEnd"] == "07:00"
    assert out["avatar"] == "fox" and out["color"] == "#7c3aed"
    # A picture is cut to three emoji, however many characters each is made of.
    family, thumb, flag = "👨\u200d👩\u200d👧\u200d👦", "👍🏽", "🇫🇷"
    for sent, kept in ((f"{family}{thumb}{flag}🚀", f"{family}{thumb}{flag}"), ("🇫🇷🇩🇪🇮🇹🇪🇸", "🇫🇷🇩🇪🇮🇹"), (" ❤️ 🦊 ", "❤️🦊"), ("Avatar", "Ava"), ("", None)):
        assert put_rules(client, "kA", {"avatar": sent}).json()["avatar"] == kept, sent
    assert put_rules(client, "kA", {"avatar": "a" * 101}).status_code == 400
    # Sending the GET shape back leaves the PIN alone; null removes it.
    assert put_rules(client, "kA", {"pin": True}).json()["pin"] is True
    assert put_rules(client, "kA", {"pin": None}).json()["pin"] is False
    for bad in ("12", "123456789", "12a4", 1234):
        assert put_rules(client, "kA", {"pin": bad}).status_code == 400, bad
    assert put_rules(client, "kA", {"quietStart": "20:00", "quietEnd": None}).status_code == 400
    assert put_rules(client, "kA", {"dailyLimitMinutes": 0}).status_code == 400
    assert put_rules(client, "kA", {"dailyLimitMinutes": None}).json()["dailyLimitMinutes"] is None
    # A kid's PIN works for the picker.
    put_rules(client, "kA", {"pin": "4321"})
    with get_db() as conn:
        assert conn.execute("SELECT parent_pin_hash FROM users WHERE id = 'kA'").fetchone()["parent_pin_hash"]


def test_shelf_endpoint_order_dedupe_and_unknown(client):
    h = bearer("pA", "hA")
    assert client.get("/api/household/children/kA/shelf", headers=h).json() == {"slugs": []}
    assert put_shelf(client, "kA", ["d", "a", "d", "b"]) == ["d", "a", "b"]
    assert client.get("/api/household/children/kA/shelf", headers=h).json() == {"slugs": ["d", "a", "b"]}
    r = client.put("/api/household/children/kA/shelf", json={"slugs": ["a", "nope"]}, headers=h)
    assert r.status_code == 400
    assert client.get("/api/household/children/kA/shelf", headers=h).json() == {"slugs": ["d", "a", "b"]}
    assert put_shelf(client, "kA", []) == []


def test_admin_user_patch_still_works(client):
    r = client.patch("/api/admin/users/kA", json={"daily_limit_minutes": 30, "quiet_start": "20:00", "quiet_end": "07:00"}, headers=bearer("pA", "hA"))
    assert r.status_code == 200
    assert client.get("/api/household/children/kA/rules", headers=bearer("pA", "hA")).json()["dailyLimitMinutes"] == 30


# --- isolation and permissions ------------------------------------------------------------------


def test_other_households_children_are_not_found(client):
    for who in (("pA", "hA"), ("oA", "hA")):
        h = bearer(*who)
        assert client.get("/api/household/children/kB/rules", headers=h).status_code == 404
        assert put_rules(client, "kB", {"curated": True}, who).status_code == 404
        assert client.get("/api/household/children/kB/shelf", headers=h).status_code == 404
        assert client.put("/api/household/children/kB/shelf", json={"slugs": ["a"]}, headers=h).status_code == 404
        assert client.post("/api/household/children/kB/lock-current", headers=h).status_code == 404
        # An adult is not a child.
        assert client.get("/api/household/children/oA/rules", headers=h).status_code == 404
    assert client.get("/api/household/children/kA/rules", headers=bearer("oB", "hB")).status_code == 404
    with get_db() as conn:
        assert conn.execute("SELECT curated FROM users WHERE id = 'kB'").fetchone()["curated"] == 0


def test_children_and_outsiders_are_refused(client, KID):
    assert client.get("/api/household/children/kA2/rules", headers=KID).status_code == 403
    assert client.put("/api/household/children/kA/shelf", json={"slugs": ["a"]}, headers=KID).status_code == 403
    assert client.get("/api/household/children/kA/rules").status_code == 401


def test_server_admin_manages_every_familys_children(client, KID):
    root = ("root", None)
    h = bearer(*root)
    with get_db() as conn:
        # What is shared with the child's own family is what counts.
        sharing.unshare_cards(conn, ["hB"], ["d"])
    assert put_rules(client, "kB", {"curated": True, "birthday": "2019-05-31"}, root).json()["birthday"] == "2019-05-31"
    assert put_shelf(client, "kB", ["b", "a"], root) == ["b", "a"]
    assert client.put("/api/household/children/kB/shelf", json={"slugs": ["d"]}, headers=h).status_code == 400
    assert client.put("/api/household/children/kB/app-password", json={"password": "Sunny-Meadow-42!"}, headers=h).status_code == 200
    assert client.get("/api/household/children/kB/rules", headers=bearer("oB", "hB")).json()["hasAppPassword"] is True

    options = client.get("/api/admin/users/kB/options", headers=h).json()
    assert options["family"]["name"] == "hB"
    assert [c["slug"] for c in options["family"]["cards"]] == ["a", "b", "c"]
    assert options["family"]["cards"][0]["card"] == {"Title": "Book a"}
    assert client.get("/api/admin/users/oB/options", headers=h).json()["family"] is None

    # Adults are not children, nobody else gets in, and an API token stays out.
    assert client.get("/api/household/children/oB/rules", headers=h).status_code == 404
    assert client.get("/api/admin/users/nobody/options", headers=h).status_code == 404
    for who in (bearer("oA", "hA"), KID):
        assert client.get("/api/admin/users/kB/options", headers=who).status_code == 403
        assert client.put("/api/admin/users/kB/player-layout", json={"preset": "simple"}, headers=who).status_code == 403
    admin = {"id": "root", "server_admin": True, "via_token": True, "household_id": None}
    with pytest.raises(HTTPException) as refused:
        routes_children.managed_child("kB", admin)
    assert refused.value.status_code == 403


def test_server_admin_sets_an_adults_layout(client):
    h = bearer("root", None)
    assert client.put("/api/admin/users/oB/player-layout", json={"preset": "simple"}, headers=h).json()["preset"] == "simple"
    assert client.get("/api/admin/users/oB/options", headers=h).json()["playerLayout"]["preset"] == "simple"
    assert client.put("/api/admin/users/nobody/player-layout", json={"preset": "simple"}, headers=h).status_code == 404


def test_locked_session_cannot_change_rules(client):
    h = bearer("pA", "hA")
    assert client.post("/api/auth/lock", headers=h).status_code == 200
    assert client.get("/api/household/children/kA/rules", headers=h).status_code == 403


def test_one_adult_in_two_households_sees_only_the_active_one(client):
    with get_db() as conn:
        add_user(conn, "both", "both", pin="7777")
        join(conn, "hA", "both", "parent")
        join(conn, "hB", "both", "parent")
    assert client.get("/api/household/children/kA/rules", headers=bearer("both", "hA")).status_code == 200
    assert client.get("/api/household/children/kA/rules", headers=bearer("both", "hB")).status_code == 404
    assert client.get("/api/household/children/kB/rules", headers=bearer("both", "hB")).status_code == 200


# --- digest and analytics scoping ---------------------------------------------------------------


def seed_plays(conn):
    now = time.time()
    for uid in ("kA", "kA2", "kB", "oA", "oB"):
        conn.execute(
            "INSERT INTO play_sessions (user_id, session_key, card_slug, card_title, started_at, last_at, listen_sec) "
            "VALUES (?, 's', 'a', 'Book a', ?, ?, 120)",
            (uid, now - 60, now),
        )


def test_digest_is_scoped_to_the_household(client, KID):
    with get_db() as conn:
        seed_plays(conn)
    names = lambda r: sorted(k["id"] for k in r.json()["kids"])  # noqa: E731
    assert names(client.get("/api/admin/digest", headers=bearer("pA", "hA"))) == ["kA", "kA2"]
    assert names(client.get("/api/admin/digest", headers=bearer("oB", "hB"))) == ["kB"]
    # The server admin keeps the global view.
    assert names(client.get("/api/admin/digest", headers=bearer("root", None))) == ["kA", "kA2", "kB"]
    assert names(client.get("/api/admin/digest", params={"scope": "household"}, headers=bearer("root", "hA"))) == []
    assert client.get("/api/admin/digest", headers=KID).status_code == 403
    mine = {k["id"]: k for k in client.get("/api/admin/digest", headers=bearer("pA", "hA")).json()["kids"]}
    assert mine["kA"]["plays"] == 1 and mine["kA2"]["plays"] == 1


def test_digest_and_analytics_carry_the_pictures(client, monkeypatch):
    monkeypatch.setattr(routes_analytics, "avatar_url", lambda uid: f"/api/avatars/{uid}?v=1" if uid == "kA" else None)
    with get_db() as conn:
        seed_plays(conn)
        conn.execute("UPDATE users SET avatar = 'X', color = '#1971c2' WHERE id = 'kA2'")
    parent = bearer("pA", "hA")
    digest = {k["id"]: k for k in client.get("/api/admin/digest", headers=parent).json()["kids"]}
    people = {p["id"]: p for p in client.get("/api/admin/analytics", headers=parent).json()["people"]}
    for by_id in (digest, people):
        assert by_id["kA"]["avatarUrl"] == "/api/avatars/kA?v=1"
        assert (by_id["kA2"]["avatarUrl"], by_id["kA2"]["avatar"], by_id["kA2"]["color"]) == (None, "X", "#1971c2")
    one = client.get("/api/admin/analytics", params={"user_id": "kA"}, headers=parent).json()
    assert one["user"]["avatarUrl"] == "/api/avatars/kA?v=1"


def test_analytics_and_history_are_scoped_to_the_household(client, KID):
    with get_db() as conn:
        seed_plays(conn)
    a = client.get("/api/admin/analytics", headers=bearer("pA", "hA")).json()
    assert {p["id"] for p in a["people"]} == {"pA", "kA", "kA2"}
    assert a["summary"]["plays"] == 2 and a["totalPeople"] == 3
    assert client.get("/api/admin/analytics", params={"user_id": "kB"}, headers=bearer("pA", "hA")).status_code == 404
    everyone = client.get("/api/admin/analytics", headers=bearer("root", None)).json()
    assert everyone["summary"]["plays"] == 5
    hist = client.get("/api/admin/history", headers=bearer("oB", "hB")).json()
    assert {p["userId"] for p in hist["plays"]} == {"kB", "oB"}
    assert client.get("/api/admin/history", params={"user_id": "kB"}, headers=bearer("pA", "hA")).json()["total"] == 0
    assert client.get("/api/admin/analytics", headers=KID).status_code == 403


def test_parent_sees_self_and_children_not_other_adults(client):
    with get_db() as conn:
        seed_plays(conn)
    owner, parent = bearer("oA", "hA"), bearer("pA", "hA")
    a = client.get("/api/admin/analytics", headers=owner).json()
    assert {p["id"] for p in a["people"]} == {"oA", "kA", "kA2"}
    assert a["summary"]["plays"] == 3
    assert client.get("/api/admin/analytics", params={"user_id": "pA"}, headers=owner).status_code == 404
    assert client.get("/api/admin/analytics", params={"user_id": "oA"}, headers=parent).status_code == 404
    assert client.get("/api/admin/analytics", params={"user_id": "kA"}, headers=parent).status_code == 200
    assert client.get("/api/admin/analytics", params={"user_id": "pA"}, headers=parent).status_code == 200
    hist = client.get("/api/admin/history", headers=parent).json()
    assert {p["userId"] for p in hist["plays"]} == {"kA", "kA2"}
    assert client.get("/api/admin/history", params={"user_id": "oA"}, headers=parent).json()["total"] == 0
    kids = client.get("/api/admin/digest", headers=parent).json()["kids"]
    assert sorted(k["id"] for k in kids) == ["kA", "kA2"]


def test_account_list_hides_other_adults_usage(client):
    with get_db() as conn:
        seed_plays(conn)
        conn.execute("UPDATE play_sessions SET ip_address = '1.2.3.4'")
    rows = {u["id"]: u for u in client.get("/api/admin/users", headers=bearer("pA", "hA")).json()["users"]}
    assert set(rows) == {"oA", "pA", "kA", "kA2"}
    for k in ("plays", "listenSec", "apps", "lastSeenAt", "lastSeenApp", "lastSeenIp", "failedLogins7d"):
        assert rows["oA"][k] is None
    assert rows["kA"]["plays"] == 1 and rows["kA"]["lastSeenIp"] == "1.2.3.4"
    assert rows["pA"]["plays"] == 0 and rows["pA"]["apps"] == []
    everyone = {u["id"]: u for u in client.get("/api/admin/users", headers=bearer("root", None)).json()["users"]}
    assert everyone["oA"]["plays"] == 1


def test_approvals_are_per_household(client):
    with get_db() as conn:
        conn.execute("INSERT INTO card_first_seen (card_slug, first_seen) VALUES ('a', 9999999999)")
    put_rules(client, "kA", {"requireApproval": True})
    mine = client.get("/api/admin/approvals", headers=bearer("pA", "hA")).json()
    assert mine["kids"] == 1 and "a" in [c["slug"] for c in mine["cards"]]
    theirs = client.get("/api/admin/approvals", headers=bearer("oB", "hB")).json()
    assert theirs["kids"] == 0 and theirs["cards"] == []


# --- app password for Audiobookshelf apps --------------------------------------------------------


def set_app_password(client, kid="kA", password="Quiet-harbour", who=("pA", "hA")):
    return client.put(f"/api/household/children/{kid}/app-password", json={"password": password}, headers=bearer(*who))


def abs_login(client, username, password):
    return client.post("/login", json={"username": username, "password": password})


def test_app_password_set_and_remove(client):
    assert set_app_password(client, password="short").status_code == 400
    assert set_app_password(client, who=("pA", "hA")).json()["hasAppPassword"] is True
    assert client.get("/api/household/children/kA/rules", headers=bearer("pA", "hA")).json()["hasAppPassword"] is True
    # Another household's parent and the child cannot touch it.
    assert set_app_password(client, who=("oB", "hB")).status_code == 404
    assert set_app_password(client, who=("kA", "hA")).status_code == 403
    r = client.delete("/api/household/children/kA/app-password", headers=bearer("pA", "hA"))
    assert r.status_code == 200 and r.json()["hasAppPassword"] is False


def test_abs_login_for_child_uses_app_password_only(client):
    # No app password yet, and the account password never works.
    assert abs_login(client, "Bo", "Quiet-harbour").status_code == 401
    assert abs_login(client, "Bo", "pw").status_code == 401
    set_app_password(client)
    assert abs_login(client, "Bo", "wrong-password").status_code == 401
    assert abs_login(client, "Bo", "pw").status_code == 401
    r = abs_login(client, "Bo", "Quiet-harbour")
    assert r.status_code == 200, r.text
    user = r.json()["user"]
    assert user["type"] == "user" and user["permissions"]["download"] is False
    assert user["permissions"]["update"] is False and user["permissions"]["delete"] is False
    # Removing the password locks the app out again.
    client.delete("/api/household/children/kA/app-password", headers=bearer("pA", "hA"))
    assert abs_login(client, "Bo", "Quiet-harbour").status_code == 401
    # The normal login stays closed to children.
    assert client.post("/api/auth/login", json={"username": "Bo", "password": "Quiet-harbour"}).status_code in (401, 403)


def test_abs_child_token_is_filtered_and_rested(client):
    set_app_password(client)
    put_shelf(client, "kA", ["a"])
    put_rules(client, "kA", {"curated": True})
    token = abs_login(client, "Bo", "Quiet-harbour").json()["user"]["token"]
    kid = {"Authorization": f"Bearer {token}"}
    items = client.get("/api/libraries/main/items", headers=kid).json()["results"]
    assert {i["id"] for i in items} == {"a"}
    assert client.get("/api/items/b", headers=kid).status_code == 403
    assert client.post("/api/items/b/play", json={}, headers=kid).status_code == 403
    play = client.post("/api/items/a/play", json={}, headers=kid)
    assert play.status_code == 200
    # Adult-only collection routes stay closed.
    assert client.post("/api/collections", json={"name": "x"}, headers=kid).status_code in (401, 403)
    # Quiet hours around the clock stop play, sync and the header-less track URL.
    put_rules(client, "kA", {"quietStart": "00:00", "quietEnd": "23:59"})
    r = client.post("/api/items/a/play", json={}, headers=kid)
    assert r.status_code == 403
    session = play.json()["id"]
    assert client.post(f"/api/session/{session}/sync", json={"currentTime": 1}, headers=kid).status_code == 403
    assert client.get(f"/public/session/{session}/track/1").status_code == 403
