"""Sharing cards with households: what each household sees, and how shares change.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import archives, auth, collection_store, db, parental, ratelimit, sharing
from backend import routes_abs, routes_analytics, routes_auth, routes_children, routes_collections, routes_family
from backend import routes_library, routes_sharing, routes_streams
from backend.db import get_db, hash_secret

SLUGS = ["a", "b", "c", "d"]
CARDS = [
    {
        "slug": s,
        "card": {"Title": f"Book {s}"},
        "archiveName": f"{s}.7z",
        "coverUrl": f"/cache/{s}/cover.png",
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


A = lambda: bearer("oA", "hA")  # noqa: E731
B = lambda: bearer("oB", "hB")  # noqa: E731
ROOT = lambda: bearer("root", "hA")  # noqa: E731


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
        add_user(conn, "kA", "Bo", "kid", pin="3333")
        add_user(conn, "oB", "ownerB", pin="5555")
        add_user(conn, "kB", "kidB", "kid")
        for hid, uid, role in (("hA", "oA", "owner"), ("hA", "kA", "kid"), ("hB", "oB", "owner"), ("hB", "kB", "kid")):
            join(conn, hid, uid, role)
        join(conn, "hA", "root", "parent")
        conn.execute("UPDATE households SET owner_id = 'oA' WHERE id = 'hA'")
        conn.execute("UPDATE households SET owner_id = 'oB' WHERE id = 'hB'")
        # Household A has a, b and c; household B has nothing yet.
        sharing.share_cards(conn, ["hA"], ["a", "b", "c"])
    cache = tmp_path / "cache"
    for s in SLUGS:
        (cache / s).mkdir(parents=True)
        (cache / s / "cover.png").write_bytes(b"\x89PNG")
    lib = lambda: [dict(c) for c in CARDS]  # noqa: E731
    monkeypatch.setattr(archives, "_scanned", None)
    for mod in (archives, routes_children, routes_library, routes_streams, routes_abs, routes_collections, routes_sharing):
        monkeypatch.setattr(mod, "build_library", lib)
    monkeypatch.setattr(routes_library, "CACHE_DIR", cache)
    archives_dir = tmp_path / "archives"
    archives_dir.mkdir()
    for s in SLUGS:
        (archives_dir / f"{s}.7z").write_bytes(b"7z")
    monkeypatch.setattr(routes_library, "ARCHIVES_DIR", archives_dir)
    with get_db() as conn:
        db.set_setting(conn, "allow_downloads", "1")
    audio = tmp_path / "a.mp3"
    audio.write_bytes(b"0123456789")
    monkeypatch.setattr(routes_library, "ensure_audio_extracted", lambda slug, num: (CARDS[0], CARDS[0]["tracks"][0], audio))
    monkeypatch.setattr(routes_abs, "ensure_audio_extracted", lambda slug, num: (CARDS[0], CARDS[0]["tracks"][0], audio))
    app = FastAPI()
    for r in (
        routes_auth.router, routes_family.router, routes_children.router, routes_library.router, routes_streams.router,
        routes_analytics.router, routes_abs.router, routes_collections.router, routes_sharing.router,
    ):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def library(client, headers, **params):
    r = client.get("/api/library", params=params, headers=headers)
    assert r.status_code == 200, r.text
    return sorted(c["slug"] for c in r.json()["cards"])


def stored_collection(name, slugs):
    with get_db() as conn:
        return collection_store.create(conn, name, slugs)


# --- another household can't reach an unshared card ----------------------------------------------


def test_library_lists_only_shared_cards(client):
    assert library(client, A()) == ["a", "b", "c"]
    assert library(client, B()) == []
    # Search can't find it either.
    assert library(client, B(), q="Book a") == []
    assert library(client, A(), q="Book a") == ["a"]
    # Nor can the lookup by card id or the stats.
    assert client.get("/api/library/has/whatever", headers=B()).json()["exists"] is False


def test_detail_cover_stream_heartbeat_refused_for_other_household(client):
    assert client.get("/api/cards/a", headers=A()).status_code == 200
    assert client.get("/api/cards/a", headers=B()).status_code == 404
    assert client.get("/cache/a/cover.png", headers=A()).status_code == 200
    assert client.get("/cache/a/cover.png", headers=B()).status_code == 404
    assert client.get("/cache/a/cover.png").status_code == 401
    assert client.get("/api/audio/a/1", headers=A()).status_code == 200
    assert client.get("/api/audio/a/1", headers=B()).status_code == 404
    beat = {"session_id": "s1", "card_slug": "a", "state": "paused"}
    assert client.post("/api/streams/heartbeat", json=beat, headers=A()).status_code == 200
    assert client.post("/api/streams/heartbeat", json=beat, headers=B()).status_code == 404
    assert client.post("/api/library/a/up-next", headers=B()).status_code == 404
    assert client.post("/api/library/a/mark-finished", headers=B()).status_code == 404


def test_server_admin_household_view_follows_sharing_too(client):
    # root is a parent in hA: sees what hA has, not the unshared d. The admin card tools list everything.
    assert library(client, ROOT()) == ["a", "b", "c"]
    assert client.get("/api/cards/d", headers=ROOT()).status_code == 404
    tools = client.get("/api/admin/collections", headers=ROOT()).json()
    assert sorted(c["slug"] for c in tools["library"]) == SLUGS


def test_abs_api_refuses_unshared_card(client):
    assert client.get("/api/items/a", headers=A()).status_code == 200
    assert client.get("/api/items/a", headers=B()).status_code == 404
    assert client.get("/api/items/a/cover", headers=A()).status_code == 200
    assert client.get("/api/items/a/cover", headers=B()).status_code == 404
    assert client.post("/api/items/a/play", json={}, headers=B()).status_code == 404
    assert client.get("/api/abs/stream/a/1", headers=B()).status_code == 404
    assert client.get("/api/items/a/file/a-1", headers=B()).status_code == 404
    assert client.get("/api/me/progress/a", headers=B()).status_code == 404
    assert client.patch("/api/me/progress/a", json={"currentTime": 5, "duration": 60}, headers=B()).status_code == 404
    items = client.get("/api/libraries/main/items", headers=B()).json()
    assert items["results"] == []
    assert [i["id"] for i in client.get("/api/libraries/main/items", headers=A()).json()["results"]] == ["a", "b", "c"]
    found = client.get("/api/libraries/main/search", params={"q": "book"}, headers=B()).json()
    assert found["book"] == []
    personalized = client.get("/api/libraries/main/personalized", headers=B()).json()
    assert personalized[0]["entities"] == []
    session = {"id": "x1", "libraryItemId": "a", "timeListening": 5, "currentTime": 5, "duration": 60}
    out = client.post("/api/session/local", json=session, headers=B())
    assert out.status_code == 404


# --- sharing changes -----------------------------------------------------------------------------


def test_share_collection_follows_later_additions(client):
    col = stored_collection("Dinos", ["d"])
    r = client.post("/api/admin/sharing/share", json={"households": ["hB"], "collections": [str(col)]}, headers=ROOT())
    assert r.status_code == 200, r.text
    assert library(client, B()) == ["d"]
    assert client.get("/api/cards/d", headers=B()).status_code == 200
    assert client.get("/api/items/d", headers=B()).status_code == 200
    # A card added to the collection afterwards shows up with no further step.
    with get_db() as conn:
        collection_store.set_slugs(conn, col, ["d", "b"])
    assert library(client, B()) == ["b", "d"]
    # Taking it out of the collection takes it away again.
    with get_db() as conn:
        collection_store.set_slugs(conn, col, ["d"])
    assert library(client, B()) == ["d"]
    client.post("/api/admin/sharing/unshare", json={"households": ["hB"], "collections": [str(col)]}, headers=ROOT())
    assert library(client, B()) == []


def test_share_automatic_collection(client, monkeypatch):
    cards = [dict(c, card={"Title": f"Dinosaurs: {c['slug']}"}) for c in CARDS[:3]] + [CARDS[3]]
    monkeypatch.setattr(archives, "_scanned", None)
    for mod in (archives, routes_children, routes_library, routes_streams, routes_abs, routes_collections, routes_sharing):
        monkeypatch.setattr(mod, "build_library", lambda: [dict(c) for c in cards])
    key = "auto:Dinosaurs"
    r = client.post("/api/admin/sharing/share", json={"households": ["hB"], "collections": [key]}, headers=ROOT())
    assert r.status_code == 200, r.text
    assert library(client, B()) == ["a", "b", "c"]
    # Editing the automatic collection stores it; the share moves with it.
    col = client.get("/api/admin/collections", headers=ROOT()).json()["collections"][0]
    client.patch(f"/api/admin/collections/{col['key']}", json={"slugs": ["a", "b"]}, headers=ROOT())
    assert library(client, B()) == ["a", "b"]


def test_unknown_targets_are_refused(client):
    r = client.post("/api/admin/sharing/share", json={"households": ["hB"], "collections": ["999"]}, headers=ROOT())
    assert r.status_code == 404
    r = client.post("/api/admin/sharing/share", json={"households": ["hB"], "cards": ["zzz"]}, headers=ROOT())
    assert r.status_code == 400
    r = client.post("/api/admin/sharing/share", json={"households": ["nope"], "cards": ["a"]}, headers=ROOT())
    assert r.status_code == 404


def test_admin_endpoints_share_unshare_and_toggle(client):
    for who in (A(), B(), bearer("kA", "hA")):
        assert client.get("/api/admin/sharing", headers=who).status_code == 403
        assert client.post("/api/admin/sharing/share", json={"households": ["all"], "cards": ["a"]}, headers=who).status_code == 403
        assert client.put("/api/admin/households/hB/sharing", json={"autoNewCards": True}, headers=who).status_code == 403
    r = client.post("/api/admin/sharing/share", json={"households": ["all"], "cards": ["d"]}, headers=ROOT())
    assert {h["id"] for h in r.json()["households"]} == {"hA", "hB"}
    assert library(client, B()) == ["d"] and library(client, A()) == ["a", "b", "c", "d"]
    client.post("/api/admin/sharing/unshare", json={"households": ["hB"], "cards": ["d"]}, headers=ROOT())
    assert library(client, B()) == []
    r = client.put("/api/admin/households/hB/sharing", json={"autoNewCards": True, "cards": ["a", "b"]}, headers=ROOT())
    assert r.status_code == 200 and r.json()["autoNewCards"] is True and r.json()["cards"] == ["a", "b"]
    assert library(client, B()) == ["a", "b"]
    listed = {h["id"]: h for h in client.get("/api/admin/sharing", headers=ROOT()).json()["households"]}
    assert listed["hB"]["visibleCount"] == 2 and listed["hA"]["autoNewCards"] is False


def test_new_cards_go_to_households_that_want_them(client):
    with get_db() as conn:
        conn.execute("UPDATE households SET auto_new_cards = 1 WHERE id = 'hB'")
        db.set_setting(conn, "sharing_migrated", "1")
        sharing.on_scan(conn, [{"slug": "e"}], ["e"])
        assert [r["household_id"] for r in conn.execute("SELECT household_id FROM household_card_shares WHERE card_slug = 'e'")] == ["hB"]
        # A card that is not new is left alone.
        sharing.on_scan(conn, [{"slug": "f"}], [])
        assert conn.execute("SELECT 1 FROM household_card_shares WHERE card_slug = 'f' AND household_id = 'hB'").fetchone() is None
        sharing.auto_share(conn, ["g"])
        assert conn.execute("SELECT 1 FROM household_card_shares WHERE card_slug = 'g' AND household_id = 'hA'").fetchone() is None
    # Turning it off stops it.
    client.put("/api/admin/households/hB/sharing", json={"autoNewCards": False}, headers=ROOT())
    with get_db() as conn:
        sharing.auto_share(conn, ["h"])
        assert conn.execute("SELECT 1 FROM household_card_shares WHERE card_slug = 'h'").fetchone() is None


def test_migration_keeps_existing_visibility_and_is_idempotent(client):
    with get_db() as conn:
        conn.execute("DELETE FROM household_card_shares")
        conn.execute("DELETE FROM app_settings WHERE key = 'sharing_migrated'")
        conn.execute("DELETE FROM household_collection_shares")
        conn.execute("UPDATE households SET auto_new_cards = 0")
        cards = [dict(c) for c in CARDS]
        sharing.on_scan(conn, cards, [])
        first = sorted(tuple(r) for r in conn.execute("SELECT household_id, card_slug FROM household_card_shares"))
        sharing.on_scan(conn, cards, [])
        second = sorted(tuple(r) for r in conn.execute("SELECT household_id, card_slug FROM household_card_shares"))
        assert first == second and len(first) == 2 * len(SLUGS)
        assert [r["auto_new_cards"] for r in conn.execute("SELECT auto_new_cards FROM households")] == [1, 1]
        # A household made afterwards starts empty and does not get the grant on later scans.
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('hC', 'C', 'root', 1)")
        sharing.on_scan(conn, cards, [])
        assert conn.execute("SELECT COUNT(*) FROM household_card_shares WHERE household_id = 'hC'").fetchone()[0] == 0
        assert conn.execute("SELECT auto_new_cards FROM households WHERE id = 'hC'").fetchone()[0] == 0
    assert library(client, A()) == SLUGS and library(client, B()) == SLUGS


def test_init_sharing_is_idempotent(client):
    with get_db() as conn:
        sharing.init_sharing(conn)
        sharing.init_sharing(conn)
        assert conn.execute("SELECT COUNT(*) FROM household_card_shares").fetchone()[0] == 3


# --- household tools only reach shared cards -----------------------------------------------------


def test_parent_cannot_put_unshared_card_on_a_shelf(client):
    with get_db() as conn:
        conn.execute("UPDATE users SET curated = 1 WHERE id = 'kB'")
    r = client.put("/api/household/children/kB/shelf", json={"slugs": ["a"]}, headers=B())
    assert r.status_code == 400
    r = client.put("/api/household/children/kA/shelf", json={"slugs": ["a", "d"]}, headers=A())
    assert r.status_code == 400
    r = client.put("/api/household/children/kA/shelf", json={"slugs": ["a"]}, headers=A())
    assert r.status_code == 200
    r = client.put("/api/household/children/kB/rules", json={"storyLock": True, "storyLockSlug": "a"}, headers=B())
    assert r.status_code == 400


def test_more_books_shows_only_what_the_household_has(client):
    with get_db() as conn:
        conn.execute("UPDATE users SET curated = 1 WHERE id = 'kA'")
        parental.set_shelf(conn, "kA", ["a"])
    kid = {"Authorization": f"Bearer {auth.create_access_token('kA', 'x', 'kid', household_id='hA')}"}
    assert library(client, kid) == ["a"]
    with get_db() as conn:
        key = auth.session_key(kid["Authorization"].split()[1], auth.decode_access_token(kid["Authorization"].split()[1]))
        conn.execute("INSERT INTO parent_unlocked_sessions (key, expires_at) VALUES (?, 9999999999)", (key,))
    assert library(client, kid, all=1) == ["a", "b", "c"]
    assert client.post("/api/household/children/me/shelf", json={"slug": "d"}, headers=kid).status_code == 404
    assert client.post("/api/household/children/me/shelf", json={"slug": "b"}, headers=kid).status_code == 200


def test_approvals_only_cover_shared_cards(client):
    with get_db() as conn:
        conn.execute("UPDATE users SET require_approval = 1, approval_since = 100 WHERE id = 'kA'")
        for slug, seen in (("a", 50), ("b", 50), ("c", 200), ("d", 200)):
            conn.execute("INSERT OR REPLACE INTO card_first_seen (card_slug, first_seen) VALUES (?, ?)", (slug, seen))
    assert [c["slug"] for c in client.get("/api/admin/approvals", headers=A()).json()["cards"]] == ["c"]
    assert client.post("/api/admin/approvals/d", headers=A()).status_code == 404
    assert client.post("/api/admin/approvals/c", headers=A()).status_code == 200


def test_history_hides_plays_of_cards_the_household_lacks(client):
    with get_db() as conn:
        for sid, slug in (("p1", "a"), ("p2", "d")):
            conn.execute(
                "INSERT INTO play_sessions (user_id, session_key, card_slug, card_title, client_name, started_at, last_at, listen_sec) "
                "VALUES ('kA', ?, ?, ?, 'Web', 1000, 1100, 60)",
                (sid, slug, f"Book {slug}"),
            )
    plays = client.get("/api/admin/history", params={"days": 0}, headers=A()).json()["plays"]
    assert [p["slug"] for p in plays] == ["a"]
    everyone = client.get("/api/admin/history", params={"days": 0}, headers=ROOT()).json()["plays"]
    assert sorted(p["slug"] for p in everyone) == ["a", "d"]


# --- more paths: downloads, bookmarks, history, sessions, covers ---------------------------------


def _token(uid, hid):
    return auth.create_access_token(uid, "x", "parent", household_id=hid)


def test_archive_download_follows_sharing(client):
    assert client.get("/archives/a.7z", headers=A()).status_code == 200
    assert client.get("/archives/a.7z", headers=B()).status_code == 404
    assert client.get("/archives/d.7z", headers=A()).status_code == 404


def test_locked_or_curated_child_cannot_tell_unshared_from_missing(client):
    with get_db() as conn:
        conn.execute("UPDATE users SET curated = 1 WHERE id = 'kA'")
        parental.set_shelf(conn, "kA", ["a"])
    kid = bearer("kA", "hA")
    for url in ("/api/audio/d/1", "/api/cards/d", "/archives/d.7z", "/api/items/d", "/api/abs/stream/d/1"):
        assert client.get(url, headers=kid).status_code == 404, url
    # A shared book off the shelf is still refused with the reason.
    assert client.get("/api/cards/b", headers=kid).status_code == 403
    with get_db() as conn:
        conn.execute("UPDATE users SET curated = 0, story_lock = 1, story_lock_slug = 'a' WHERE id = 'kA'")
    for url in ("/api/audio/d/1", "/api/cards/d", "/archives/d.7z"):
        assert client.get(url, headers=kid).status_code == 404, url
    assert client.get("/api/cards/b", headers=kid).status_code == 403


def test_abs_user_payload_bookmarks_and_history_leave_out_unshared(client):
    with get_db() as conn:
        for slug in ("a", "d"):
            conn.execute("INSERT INTO abs_bookmarks (user_id, card_slug, time, title, created_at) VALUES ('oA', ?, 5, 'mark', 0)", (slug,))
            conn.execute(
                "INSERT INTO play_sessions (user_id, session_key, card_slug, card_title, client_name, started_at, last_at, listen_sec) "
                "VALUES ('oA', ?, ?, ?, 'Web', 1000, 1100, 60)",
                (slug, slug, f"Secret {slug}"),
            )
    me = client.get("/api/me", headers=A()).json()
    assert [b["libraryItemId"] for b in me["bookmarks"]] == ["a"]
    sessions = client.get("/api/me/listening-sessions", headers=A()).json()
    assert [x["libraryItemId"] for x in sessions["sessions"]] == ["a"] and sessions["total"] == 1
    stats = client.get("/api/me/listening-stats", headers=A()).json()
    assert list(stats["items"]) == ["a"] and "Secret d" not in str(stats) and "Secret d" not in str(sessions)
    assert stats["totalTime"] == 60


def test_abs_sessions_and_progress_writes_refused_for_unshared(client):
    with get_db() as conn:
        conn.execute("INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at) VALUES ('s9', 'oB', 'a', 60, ?)", (__import__("time").time(),))
        conn.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) VALUES ('oB', 'a', 1, 1, 60, 0, 1)")
    assert client.post("/api/session/s9/sync", json={"currentTime": 9, "timeListened": 9}, headers=B()).status_code == 404
    with get_db() as conn:
        assert conn.execute("SELECT position_sec FROM playback_progress WHERE user_id = 'oB'").fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM play_sessions WHERE user_id = 'oB'").fetchone()[0] == 0
    assert client.get("/api/me/progress/a/remove-from-continue-listening", headers=B()).status_code == 404
    # The same calls work for a household that has the card.
    with get_db() as conn:
        conn.execute("INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at) VALUES ('s8', 'oA', 'a', 60, ?)", (__import__("time").time(),))
    assert client.post("/api/session/s8/sync", json={"currentTime": 9, "timeListened": 9}, headers=A()).status_code == 200


def test_bookmarks_and_playlists_refuse_unshared_items(client):
    assert client.post("/api/me/item/d/bookmark", json={"time": 1, "title": "x"}, headers=A()).status_code == 404
    assert client.post("/api/me/item/a/bookmark", json={"time": 1, "title": "x"}, headers=B()).status_code == 404
    made = client.post("/api/playlists", json={"name": "Mine", "items": [{"libraryItemId": "d"}, {"libraryItemId": "a"}]}, headers=A())
    assert made.status_code == 200
    assert [i["libraryItemId"] for i in made.json()["items"]] == ["a"]
    pid = made.json()["id"]
    assert client.post(f"/api/playlists/{pid}/item", json={"libraryItemId": "d"}, headers=A()).status_code == 404
    batch = [{"libraryItemId": "d", "currentTime": 3, "duration": 60}, {"libraryItemId": "a", "currentTime": 3, "duration": 60}]
    assert client.patch("/api/me/progress/batch/update", json=batch, headers=A()).status_code == 200
    with get_db() as conn:
        assert [r[0] for r in conn.execute("SELECT card_slug FROM playback_progress WHERE user_id = 'oA'")] == ["a"]


def test_public_session_track_follows_sharing(client):
    import time

    with get_db() as conn:
        for sid, uid, slug in (("pub1", "oA", "a"), ("pub2", "oB", "a"), ("pub3", "oA", "d")):
            conn.execute("INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at) VALUES (?, ?, ?, 60, ?)", (sid, uid, slug, time.time()))
    assert client.get("/public/session/pub1/track/1").status_code == 200
    assert client.get("/public/session/pub2/track/1").status_code == 404
    assert client.get("/public/session/pub3/track/1").status_code == 404


def test_abs_cover_needs_a_session_and_follows_sharing(client):
    token_a, token_b = _token("oA", "hA"), _token("oB", "hB")
    assert client.get("/api/items/a/cover").status_code == 401
    assert client.get(f"/api/items/a/cover?token={token_a}").status_code == 200
    assert client.get(f"/api/items/a/cover?token={token_b}").status_code == 404
    assert client.get("/api/items/a/cover", headers=A()).status_code == 200


# --- migration, fresh installs and pruning -------------------------------------------------------


def test_first_scan_shares_every_card_once(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "fresh.db")
    db.init_db()  # makes the first admin and the first household
    cards = [dict(c) for c in CARDS]
    with get_db() as conn:
        first = conn.execute("SELECT id, auto_new_cards FROM households").fetchone()
        assert first["auto_new_cards"] == 1
        sharing.on_scan(conn, cards, [])
        assert sharing.shared_card_slugs(conn, first["id"]) == SLUGS
        assert db.get_setting(conn, "sharing_migrated", "0") == "1"
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('later', 'Later', ?, 1)", (conn.execute("SELECT owner_id FROM households").fetchone()[0],))
        sharing.on_scan(conn, cards, [])
        assert sharing.shared_card_slugs(conn, "later") == []
        assert conn.execute("SELECT auto_new_cards FROM households WHERE id = 'later'").fetchone()[0] == 0


def test_migration_flag_is_set_even_with_no_households(client):
    with get_db() as conn:
        conn.execute("DELETE FROM household_card_shares")
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM app_settings WHERE key = 'sharing_migrated'")
        sharing.on_scan(conn, [dict(c) for c in CARDS], [])
        assert db.get_setting(conn, "sharing_migrated", "0") == "1"
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('hX', 'X', 'root', 1)")
        sharing.on_scan(conn, [dict(c) for c in CARDS], [])
        assert sharing.shared_card_slugs(conn, "hX") == []


def test_scan_keeps_shares_of_cards_missing_from_a_scan(client):
    with get_db() as conn:
        sharing.share_cards(conn, ["hB"], ["gone"])
        db.set_setting(conn, "sharing_migrated", "1")
        sharing.on_scan(conn, [], [])
        assert sharing.shared_card_slugs(conn, "hB") == ["gone"]
        sharing.on_scan(conn, [dict(c) for c in CARDS], [])
        assert sharing.shared_card_slugs(conn, "hB") == ["gone"]
        assert sharing.shared_card_slugs(conn, "hA") == ["a", "b", "c"]


def test_one_familys_shares_come_with_what_can_be_shared(client):
    col = stored_collection("Tales", ["a", "b"])
    client.post("/api/admin/sharing/share", json={"households": ["hA"], "collections": [str(col)]}, headers=ROOT())
    assert client.get("/api/admin/households/hA/sharing", headers=A()).status_code == 403
    assert client.get("/api/admin/households/nope/sharing", headers=ROOT()).status_code == 404
    got = client.get("/api/admin/households/hA/sharing", headers=ROOT()).json()
    assert got["collections"] == [str(col)]
    assert got["cards"] == ["a", "b", "c"]
    assert {"key": str(col), "name": "Tales", "count": 2} in got["choices"]["collections"]
    assert [b["slug"] for b in got["choices"]["library"]] == SLUGS
    assert got["choices"]["library"][0]["title"] == "Book a"
