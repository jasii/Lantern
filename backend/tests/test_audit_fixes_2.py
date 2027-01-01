"""Second round of hardening: what removing a home device ends, the parent lock, bounds on reported numbers, archive
uploads, biometric unlock's address and the first-start password.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_audit_fixes_2.py
"""
import json
import shutil
import subprocess
import threading
import time
from types import SimpleNamespace

import pytest
from fastapi import HTTPException

from backend import archives, auth, config, db, home_devices, limits, routes_abs, routes_auth, routes_streams, sharing, startup_checks
from backend.db import get_db
from backend.tests.test_audit_fixes import bearer, client, device_ids  # noqa: F401

HEADER = "X-Lantern-Family"


def sign_in(c, name="ownerA", **headers):
    r = c.post("/api/auth/login", json={"username": name, "password": "password1", "client": "app"}, headers=headers)
    assert r.status_code == 200, r.text
    c.cookies.clear()
    return r.json()


def auth_header(token):
    return {"Authorization": f"Bearer {token}"}


def me(c, token):
    return c.get("/api/auth/me", headers=auth_header(token)).status_code


def ties():
    with get_db() as conn:
        return [dict(r) for r in conn.execute("SELECT * FROM family_device_sessions")]


def age(monkeypatch, seconds):
    """Every session counts as made this long ago."""
    from backend import routes_family

    monkeypatch.setattr(routes_family, "FRESH_SESSION_SECONDS", -seconds)


# --- removing a device -------------------------------------------------------------------------------------------


def test_removing_a_device_ends_the_password_sign_in_made_on_it(client):
    phone = sign_in(client)
    other = sign_in(client)
    assert me(client, phone["token"]) == 200
    r = client.delete(f"/api/household/devices/{phone['device']['id']}", headers=auth_header(other["token"]))
    assert r.status_code == 200, r.text
    assert me(client, phone["token"]) == 401
    assert me(client, other["token"]) == 200


def test_a_removed_phone_cannot_make_itself_a_device_again(client, monkeypatch):
    phone = sign_in(client, "both")
    picked = client.post("/api/auth/household", json={"id": "hA", "client": "app"}, headers=auth_header(phone["token"])).json()
    client.cookies.clear()
    boss = sign_in(client)
    assert client.delete(f"/api/household/devices/{picked['device']['id']}", headers=auth_header(boss["token"])).status_code == 200
    before = device_ids()
    r = client.post("/api/auth/household", json={"id": "hB", "client": "app"}, headers=auth_header(picked["token"]))
    assert r.status_code == 401
    # Nor can an old sign-in that never belonged to a device.
    age(monkeypatch, 1)
    r = client.post("/api/auth/household", json={"id": "hB", "client": "app"}, headers=bearer("both", "hA"))
    assert r.status_code == 403 and "Sign in again" in r.json()["detail"]
    assert device_ids() == before


def test_a_phone_that_is_a_device_can_still_change_family_later(client, monkeypatch):
    phone = sign_in(client, "both")
    a = client.post("/api/auth/household", json={"id": "hA", "client": "app"}, headers=auth_header(phone["token"])).json()
    client.cookies.clear()
    age(monkeypatch, 1)
    b = client.post("/api/auth/household", json={"id": "hB", "client": "app"}, headers=auth_header(a["token"]))
    assert b.status_code == 200, b.text
    client.cookies.clear()
    assert b.json()["device"]["created"] is True
    # Back again without the old device token: the same device, not one more.
    again = client.post("/api/auth/household", json={"id": "hA", "client": "app"}, headers=auth_header(b.json()["token"])).json()
    assert again["device"]["id"] == a["device"]["id"] and again["deviceToken"] != a["deviceToken"]


def test_signing_in_again_on_a_device_keeps_it_and_is_tied_to_it(client):
    first = sign_in(client)
    second = sign_in(client, **{HEADER: first["deviceToken"]})
    assert second["device"]["id"] == first["device"]["id"] and "deviceToken" not in second
    boss = sign_in(client)
    client.delete(f"/api/household/devices/{first['device']['id']}", headers=auth_header(boss["token"]))
    assert me(client, second["token"]) == 401


def test_removing_a_device_ends_its_open_playback(client):
    phone, boss = sign_in(client), sign_in(client)
    with get_db() as conn:
        key = next(t["key"] for t in ties() if t["device_id"] == phone["device"]["id"])
        cols = {c["name"] for c in conn.execute("PRAGMA table_info(abs_sessions)")}
        assert "sign_in_key" in cols, cols
        conn.execute(
            "INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at, sign_in_key) VALUES ('p1', 'oA', 'x', 10, ?, ?)",
            (time.time(), key),
        )
    client.delete(f"/api/household/devices/{phone['device']['id']}", headers=auth_header(boss["token"]))
    with get_db() as conn:
        assert not conn.execute("SELECT 1 FROM abs_sessions WHERE session_id = 'p1'").fetchone()


def test_stopping_your_own_device_keeps_your_password_sign_in_but_not_a_picked_profile(client):
    phone = sign_in(client)
    h = {**auth_header(phone["token"]), HEADER: phone["deviceToken"]}
    assert client.delete("/api/auth/family-device", headers=h).status_code == 200
    assert me(client, phone["token"]) == 200

    phone = sign_in(client)
    picked = client.post("/api/auth/switch", json={"user_id": "oA", "pin": "1111"}, headers={HEADER: phone["deviceToken"]}).json()["token"]
    client.cookies.clear()
    assert client.delete("/api/auth/family-device", headers={**auth_header(picked), HEADER: phone["deviceToken"]}).status_code == 200
    assert me(client, picked) == 401


def test_ties_outlast_the_sign_in_and_follow_a_password_change(client):
    phone = sign_in(client)
    tie = next(t for t in ties() if t["device_id"] == phone["device"]["id"])
    assert tie["expires_at"] - time.time() > auth.REFRESH_EXPIRE_DAYS * 86400
    with get_db() as conn:
        conn.execute("UPDATE family_device_sessions SET expires_at = ?", (time.time() + 60,))
    home_devices.extend_ties(tie["key"])
    assert ties()[0]["expires_at"] - time.time() > auth.REFRESH_EXPIRE_DAYS * 86400

    r = client.post(
        "/api/auth/password",
        json={"current_password": "password1", "new_password": "Harbour-lights-9!", "client": "app"},
        headers=auth_header(phone["token"]),
    )
    assert r.status_code == 200, r.text
    client.cookies.clear()
    assert me(client, r.json()["token"]) == 200
    gone = client.delete(f"/api/auth/family-devices/{phone['device']['id']}", headers=bearer("root", None, "admin"))
    assert gone.status_code == 200, gone.text
    assert me(client, r.json()["token"]) == 401


def test_deleting_a_family_ends_its_devices_and_their_sign_ins(client):
    phone = sign_in(client)
    r = client.request("DELETE", "/api/admin/households/hA", json={"confirm": True}, headers=bearer("root", None, "admin"))
    assert r.status_code == 200, r.text
    assert not device_ids()
    assert me(client, phone["token"]) == 401


# --- the parent lock ---------------------------------------------------------------------------------------------


def test_the_lock_stays_with_the_device_until_an_adult_lifts_it(client):
    phone = sign_in(client)
    h = {HEADER: phone["deviceToken"]}

    def pick(**body):
        r = client.post("/api/auth/switch", json=body, headers=h)
        client.cookies.clear()
        return r

    child = pick(user_id="kA").json()["token"]
    assert client.post("/api/auth/lock", headers={**auth_header(child), **h}).status_code == 200
    # Dropping the locked session used to be enough to start another without the lock.
    refused = pick(user_id="kA")
    assert refused.status_code == 403 and refused.json()["detail"] == "Parent lock is on"
    assert pick(user_id="oA", pin="0000").status_code == 403
    assert pick(user_id="kA").status_code == 403
    assert pick(user_id="oA", pin="1111").status_code == 200
    assert pick(user_id="kA").status_code == 200


def test_a_password_sign_in_or_the_pin_on_the_locked_screen_lifts_the_lock(client):
    phone = sign_in(client)
    h = {HEADER: phone["deviceToken"]}
    child = client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h).json()["token"]
    client.cookies.clear()
    locked = {**auth_header(child), **h}
    assert client.post("/api/auth/lock", headers=locked).status_code == 200
    # Another family's parent, or a session elsewhere, changes nothing here.
    sign_in(client, "ownerB", **h)
    assert client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h).status_code == 403
    sign_in(client, **h)
    assert client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h).status_code == 200
    client.cookies.clear()

    assert client.post("/api/auth/lock", headers=locked).status_code == 200
    assert client.post("/api/auth/verify-pin", json={"pin": "1111"}, headers=locked).status_code == 200
    assert client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h).status_code == 200


# --- reported numbers --------------------------------------------------------------------------------------------


def test_bounds():
    assert limits.seconds(float("inf")) is None and limits.seconds("nan") is None and limits.seconds(1e300) is None
    assert limits.seconds(10**400) is None and limits.seconds({}) is None
    assert limits.seconds(-5) == 0.0 and limits.seconds("12.5") == 12.5
    assert limits.text(None) == "" and len(limits.text("x" * 999)) == limits.MAX_TEXT


@pytest.fixture()
def card(client, monkeypatch):
    with get_db() as conn:
        sharing.share_cards(conn, ["hA"], ["a"])
    c = {"slug": "a", "card": {"Title": "A"}, "tracks": [{"track": 1, "duration": 100.0}]}
    monkeypatch.setattr(routes_abs, "_visible_card", lambda user, slug: c if slug == "a" else None)
    monkeypatch.setattr(routes_abs, "_require_card", lambda user, slug: c)
    monkeypatch.setattr(routes_abs, "get_card_by_slug", lambda slug: c)
    return c


def progress():
    with get_db() as conn:
        r = conn.execute("SELECT * FROM playback_progress WHERE user_id = 'oA' AND card_slug = 'a'").fetchone()
    return dict(r) if r else None


def post_raw(c, url, body, method="POST"):
    return c.request(method, url, content=body, headers={**bearer("oA", "hA"), "Content-Type": "application/json"})


def test_heartbeat_refuses_impossible_positions_and_cuts_text(client, card):
    beat = {"session_id": "s1", "card_slug": "a", "card_title": "T" * 5000, "track_num": 1, "track_title": "t", "position_sec": 5, "duration_sec": 100, "state": "playing"}
    for bad in ({"position_sec": float("inf")}, {"duration_sec": float("nan")}, {"position_sec": 1e12}, {"track_num": 10**9}, {"track_num": -1}):
        r = post_raw(client, "/api/streams/heartbeat", json.dumps({**beat, **bad}))
        assert r.status_code == 422, (bad, r.text)
    assert post_raw(client, "/api/streams/heartbeat", json.dumps({**beat, "session_id": "s" * 500})).status_code == 422
    assert progress() is None
    r = post_raw(client, "/api/streams/heartbeat", json.dumps(beat))
    assert r.status_code == 200, r.text
    with get_db() as conn:
        assert len(conn.execute("SELECT card_title FROM active_streams").fetchone()[0]) <= limits.MAX_TEXT


def test_audiobookshelf_progress_ignores_impossible_numbers(client, card):
    assert post_raw(client, "/api/me/progress/a", '{"currentTime": 40, "duration": 100}', "PATCH").status_code == 200
    for body in ('{"currentTime": Infinity}', '{"currentTime": 1e999, "duration": NaN}', '{"duration": 1e300, "progress": 5}'):
        assert post_raw(client, "/api/me/progress/a", body, "PATCH").status_code == 200
        assert (progress()["position_sec"], progress()["total_sec"]) == (40, 100)
    post_raw(client, "/api/me/progress/a", '{"duration": 100, "progress": 7}', "PATCH")
    assert progress()["position_sec"] == 100


def test_audiobookshelf_session_sync_keeps_the_place_when_none_is_sent(client, card):
    post_raw(client, "/api/me/progress/a", '{"currentTime": 40, "duration": 100}', "PATCH")
    with get_db() as conn:
        conn.execute("INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at) VALUES ('p1', 'oA', 'a', 100, ?)", (time.time(),))
    for body in ('{"currentTime": Infinity, "timeListened": Infinity}', '{"timeListened": 5}', "[1]", '{"currentTime": "x"}'):
        r = post_raw(client, "/api/session/p1/sync", body)
        assert r.status_code == 200, r.text
        assert progress()["position_sec"] == 40
    assert post_raw(client, "/api/session/p1/sync", '{"currentTime": 60}').status_code == 200
    assert progress()["position_sec"] == 60


def test_audiobookshelf_bookmarks_and_offline_sessions_are_bounded(client, card):
    assert post_raw(client, "/api/me/item/a/bookmark", '{"time": Infinity, "title": "x"}').status_code == 400
    r = post_raw(client, "/api/me/item/a/bookmark", json.dumps({"time": 5, "title": "x" * 9000}))
    assert r.status_code == 200 and len(r.json()["title"]) == routes_abs.MAX_BOOKMARK_TITLE
    assert client.delete("/api/me/item/a/bookmark/inf", headers=bearer("oA", "hA")).status_code == 400

    assert post_raw(client, "/api/session/local", json.dumps({"id": "z" * 900, "libraryItemId": "a"})).status_code == 400
    body = '{"id": "l1", "libraryItemId": "a", "timeListening": 1e300, "currentTime": 1e300, "updatedAt": -1e300, "deviceInfo": "x"}'
    assert post_raw(client, "/api/session/local", body).status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT time_listening FROM abs_local_sessions WHERE id = 'l1'").fetchone()[0] == limits.MAX_SESSION_LISTEN
    assert client.get("/api/me/listening-sessions", headers=bearer("oA", "hA")).status_code == 200


def test_what_was_stored_before_is_repaired_at_startup(client):
    with get_db() as conn:
        conn.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, updated_at) VALUES ('oA', 'bad', 1, 9e999, 9e999, 0)")
        conn.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, updated_at) VALUES ('oA', 'good', 3, 12.5, 99, 0)")
        conn.execute("INSERT INTO listening_stats (user_id, card_slug, total_listen_sec) VALUES ('oA', 'bad', 9e999), ('oA', 'good', 77)")
        conn.execute("INSERT INTO abs_bookmarks (user_id, card_slug, time, title, created_at) VALUES ('oA', 'bad', 9e999, 'x', 0), ('oA', 'good', 4, 'x', 0)")
    db.init_db()
    with get_db() as conn:
        rows = {r["card_slug"]: (r["track_num"], r["position_sec"], r["total_sec"]) for r in conn.execute("SELECT * FROM playback_progress")}
        stats = {r["card_slug"]: r["total_listen_sec"] for r in conn.execute("SELECT * FROM listening_stats")}
        marks = [r["card_slug"] for r in conn.execute("SELECT * FROM abs_bookmarks")]
    assert rows == {"bad": (1, 0, 0), "good": (3, 12.5, 99)}
    assert stats == {"bad": 0, "good": 77} and marks == ["good"]


# --- uploads -----------------------------------------------------------------------------------------------------


def make_7z(path, files):
    src = path.parent / f"{path.stem}-src"
    src.mkdir()
    for name, data in files.items():
        (src / name).write_bytes(data)
    subprocess.run(["bsdtar", "--format=7zip", "-cf", str(path), "-C", str(src), *files], check=True)
    return path


needs_bsdtar = pytest.mark.skipif(not shutil.which("bsdtar"), reason="bsdtar is not installed")


@needs_bsdtar
def test_archive_contents_are_checked_before_unpacking(tmp_path, monkeypatch):
    ok = make_7z(tmp_path / "ok.7z", {"card.txt": b"Title: A", "01 one two.mp3": b"0" * 5000})
    archives.check_upload_contents(ok)

    zipped = tmp_path / "z.7z"
    subprocess.run(["bsdtar", "--format=zip", "-cf", str(zipped), "-C", str(tmp_path / "ok-src"), "card.txt"], check=True)
    with pytest.raises(ValueError, match="Invalid"):
        archives.check_upload_contents(zipped)

    bomb = make_7z(tmp_path / "bomb.7z", {"card.txt": b"0" * (archives.MAX_UNPACKED_TEXT + 1)})
    assert bomb.stat().st_size < 100_000
    with pytest.raises(ValueError, match="too large"):
        archives.check_upload_contents(bomb)
    for limit, value in (("MAX_UNPACKED_BYTES", 5000), ("MAX_UNPACKED_EXTRAS", 5), ("MAX_ARCHIVE_ENTRIES", 1)):
        with monkeypatch.context() as m:
            m.setattr(archives, limit, value)
            with pytest.raises(ValueError):
                archives.check_upload_contents(ok)

    (tmp_path / "ok-src" / "link.txt").symlink_to("/etc/hosts")
    linked = tmp_path / "linked.7z"
    subprocess.run(["bsdtar", "--format=7zip", "-cf", str(linked), "-C", str(tmp_path / "ok-src"), "link.txt"], check=True)
    with pytest.raises(ValueError, match="Invalid"):
        archives.check_upload_contents(linked)


@needs_bsdtar
def test_an_upload_never_replaces_another_cards_archive(client, tmp_path, monkeypatch):
    import backend.ai_suggest as ai_suggest

    folder = tmp_path / "library"
    folder.mkdir()
    monkeypatch.setattr(routes_streams, "ARCHIVES_DIR", folder)
    monkeypatch.setattr(routes_streams, "build_library", lambda: [])
    monkeypatch.setattr(routes_streams, "index_single_archive", lambda p: {"slug": p.stem, "card": {"Title": "T"}})
    monkeypatch.setattr(ai_suggest, "queue_upload", lambda slug: None)
    # Different cards, one name.
    monkeypatch.setattr(routes_streams, "read_card_meta", lambda p: {"CardID": p.stem, "Title": "Same"})
    monkeypatch.setattr(routes_streams, "safe_archive_name", lambda name, meta: "Same.7z")
    files = [make_7z(tmp_path / f"in{i}.7z", {"card.txt": f"Card {i}".encode()}) for i in range(4)]
    contents = {f.read_bytes() for f in files}
    results = []
    user = {"id": "root", "username": "root"}
    threads = [threading.Thread(target=lambda f=f: results.append(routes_streams.process_uploaded_archive(f, "Same.7z", user, "127.0.0.1"))) for f in files]
    [t.start() for t in threads]
    [t.join() for t in threads]
    assert all(r.get("ok") for r in results), results
    assert {p.read_bytes() for p in folder.iterdir()} == contents and len(list(folder.iterdir())) == 4

    bad = tmp_path / "bad.7z"
    bad.write_bytes(b"not an archive")
    out = routes_streams.process_uploaded_archive(bad, "bad.7z", user, "127.0.0.1")
    assert out["ok"] is False and "Invalid" in out["error"] and not bad.exists()


# --- setup -------------------------------------------------------------------------------------------------------


def test_biometric_unlock_belongs_to_the_configured_address(monkeypatch):
    def rp(app_origin, origin=None):
        monkeypatch.setattr(routes_auth, "APP_ORIGIN", app_origin)
        return routes_auth._resolve_rp(SimpleNamespace(headers={"origin": origin} if origin else {}))

    site = "https://books.example.net"
    assert rp(site, site) == ("books.example.net", site)
    assert rp(site + "/", site) == ("books.example.net", site)
    assert rp(site) == ("books.example.net", site)
    for other in ("https://evil.test", "http://books.example.net", "https://sub.books.example.net", "null"):
        with pytest.raises(HTTPException) as e:
            rp(site, other)
        assert e.value.status_code == 400
    # Not set up yet: as before.
    assert rp("http://localhost:8000", "http://localhost:5173") == ("localhost", "http://localhost:5173")
    assert rp("https://lantern.example.com", "https://home.test") == ("home.test", "https://home.test")


def test_first_start_needs_a_password_of_your_own(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "new.db")
    for placeholder in ("change-this-password", "lantern-admin", ""):
        monkeypatch.setattr(config, "ADMIN_PASSWORD", placeholder)
        with pytest.raises(SystemExit):
            startup_checks.refuse_placeholder_password()
    assert not (tmp_path / "new.db").exists()
    monkeypatch.setattr(config, "ADMIN_PASSWORD", "Harbour-lights-9!")
    startup_checks.refuse_placeholder_password()

    # A server that is already running starts either way, with a warning while the password is still that one.
    monkeypatch.setattr(db, "ADMIN_PASSWORD", "lantern-admin")
    db.init_db()
    monkeypatch.setattr(config, "ADMIN_PASSWORD", "lantern-admin")
    startup_checks.refuse_placeholder_password()
    assert "[warn]" in capsys.readouterr().out
    monkeypatch.setattr(config, "ADMIN_PASSWORD", "change-this-password")
    startup_checks.refuse_placeholder_password()
    assert "[warn]" not in capsys.readouterr().out
