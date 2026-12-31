"""Security hardening: API tokens and account-level actions, households without a family, sign-in abuse limits,
the body size limit, token-protected pictures and the end of playback sessions.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_security_hardening.py
"""
import asyncio
import hashlib
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import secrets
import time

import pytest
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from backend import auth, db, parental, ratelimit
from backend import routes_abs, routes_auth, routes_children, routes_family, routes_households, routes_library, routes_streams
from backend.body_limit import MAX_BODY_BYTES, BodyLimitMiddleware
from backend.db import get_db, hash_secret, log_activity

TOKEN_REFUSED = "An API token cannot do this"


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("Quiet-harbour"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


def bearer(uid, hid, role="parent", **extra):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', role, household_id=hid, **extra)}"}


def api_token(uid, scope="full"):
    raw = "yt_" + secrets.token_urlsafe(24)
    with get_db() as conn:
        conn.execute(
            "INSERT INTO api_tokens (id, user_id, name, token_hash, created_at, expires_at, scope) VALUES (?, ?, 'T', ?, 0, NULL, ?)",
            (f"tok-{secrets.token_hex(4)}", uid, hashlib.sha256(raw.encode()).hexdigest(), scope),
        )
    return {"Authorization": f"Bearer {raw}"}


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
        add_user(conn, "oB", "ownerB", pin="5555")
        add_user(conn, "both", "both", pin="7777")
        add_user(conn, "kA", "Bo", "kid")
        add_user(conn, "loner", "loner", pin="2222")
        for hid, uid, role in (
            ("hA", "oA", "owner"), ("hA", "both", "parent"), ("hA", "kA", "kid"), ("hB", "oB", "owner"), ("hB", "both", "parent"),
        ):
            join(conn, hid, uid, role)
    app = FastAPI()
    app.add_middleware(BodyLimitMiddleware)
    for r in (
        routes_auth.router, routes_family.router, routes_family.household_router, routes_households.router,
        routes_children.router, routes_streams.router, routes_abs.router, routes_library.router,
    ):
        app.include_router(r)

    @app.post("/api/admin/echo")
    async def echo(request: Request):
        return {"bytes": len(await request.body())}

    with TestClient(app) as c:
        yield c



# --- 1 and 3: API tokens and account-level actions ------------------------------------------------------------------


TOKEN_CASES = [
    # (token owner, method, path, json)
    ("both", "POST", "/api/auth/household", {"id": "hB"}),
    ("both", "POST", "/api/auth/household", {"id": "hB", "client": "app"}),
    ("both", "GET", "/api/auth/tokens", None),
    ("both", "DELETE", "/api/auth/tokens/x", None),
    ("both", "PATCH", "/api/auth/me", {"username": "renamed"}),
    ("both", "PATCH", "/api/auth/me", {"current_pin": "7777", "new_pin": "1234"}),
    ("both", "POST", "/api/auth/webauthn/register/options", {}),
    ("both", "POST", "/api/auth/webauthn/register/verify", {"credential": {}}),
    ("oA", "POST", "/api/auth/family-device", {"client": "app"}),
    ("oA", "DELETE", "/api/auth/family-device", None),
    ("oA", "DELETE", "/api/household/devices/x", None),
    ("root", "DELETE", "/api/auth/family-devices/x", None),
    ("oA", "POST", "/api/admin/users", {"username": "kid2", "role": "kid"}),
    ("root", "POST", "/api/admin/users", {"username": "adm2", "password": "Quiet-harbour", "role": "admin"}),
    ("oA", "DELETE", "/api/admin/users/kA", None),
    ("root", "DELETE", "/api/admin/users/kA", None),
    ("oA", "PATCH", "/api/admin/users/kA", {"username": "renamed"}),
    ("oA", "PATCH", "/api/admin/users/kA", {"parent_pin": "1234"}),
    ("oA", "PATCH", "/api/admin/users/kA", {"is_active": False}),
    ("root", "PATCH", "/api/admin/users/kA", {"password": "Quiet-meadow"}),
    ("root", "PATCH", "/api/admin/users/kA", {"role": "admin"}),
    ("oA", "PUT", "/api/household/children/kA/app-password", {"password": "Quiet-pebble"}),
    ("oA", "DELETE", "/api/household/children/kA/app-password", None),
    ("oA", "POST", "/api/household/invites", None),
    ("oA", "DELETE", "/api/household/invites/x", None),
    ("oA", "DELETE", "/api/household/parents/both", None),
    ("oA", "POST", "/api/household/owner", {"user_id": "both"}),
    ("root", "POST", "/api/admin/households", {"name": "N", "owner": {"username": "newo", "password": "Quiet-harbour", "pin": "1234"}}),
    ("root", "DELETE", "/api/admin/households/hB", None),
    ("root", "POST", "/api/admin/households/hB/owner", {"user_id": "oB"}),
    ("root", "POST", "/api/admin/household-invites", {}),
    ("root", "DELETE", "/api/admin/household-invites/x", None),
]


@pytest.mark.parametrize("uid,method,path,body", TOKEN_CASES, ids=[f"{c[1]} {c[2]} {c[0]}" for c in TOKEN_CASES])
def test_api_token_is_refused_for_account_level_actions(client, uid, method, path, body):
    kwargs = {"json": body} if body is not None else {}
    r = client.request(method, path, headers=api_token(uid), **kwargs)
    assert r.status_code == 403, r.text
    assert r.json()["detail"] == TOKEN_REFUSED
    with get_db() as conn:
        # Nothing was made on the way: no device, no extra user or household.
        assert conn.execute("SELECT COUNT(*) FROM family_devices").fetchone()[0] == 0
        assert conn.execute("SELECT COUNT(*) FROM households").fetchone()[0] == 2


def test_session_can_still_choose_a_family_and_make_an_app_device(client):
    h = bearer("both", "hA")
    r = client.post("/api/auth/household", headers=h, json={"id": "hB", "client": "app"})
    assert r.status_code == 200, r.text
    out = r.json()
    assert out["household"]["id"] == "hB" and out["token"] and out["refreshToken"]
    assert out["deviceToken"]
    assert client.post("/api/auth/household", headers=api_token("both"), json={"id": "hB"}).status_code == 403


def test_api_token_keeps_the_non_credential_fields_and_reads(client):
    t = api_token("oA")
    assert client.patch("/api/admin/users/kA", headers=t, json={"max_volume": 40}).status_code == 200
    assert client.patch("/api/admin/users/kA", headers=t, json={"quiet_start": "20:00", "quiet_end": "07:00"}).status_code == 200
    assert client.get("/api/admin/users", headers=t).status_code == 200
    assert client.get("/api/auth/me", headers=t).status_code == 200
    # A session does the same account-level things.
    s = bearer("oA", "hA")
    assert client.patch("/api/admin/users/kA", headers=s, json={"username": "Bobby"}).status_code == 200
    assert client.post("/api/household/invites", headers=s).status_code == 200


def test_own_password_and_pin_are_not_changed_through_the_admin_route(client):
    root = bearer("root", None, "admin")
    r = client.patch("/api/admin/users/root", headers=root, json={"password": "Quiet-orchard"})
    assert r.status_code == 400
    assert r.json()["detail"] == "Change your own password in Settings, where you confirm the current one."
    r = client.patch("/api/admin/users/oA", headers=bearer("oA", "hA"), json={"parent_pin": "1234"})
    assert r.status_code == 400 and "confirm the current one" in r.json()["detail"]
    # A server admin in no family has no Account page, so their own PIN is still set here.
    assert client.patch("/api/admin/users/root", headers=root, json={"parent_pin": "1234"}).status_code == 200
    with get_db() as conn:
        row = conn.execute("SELECT password_hash FROM users WHERE id = 'root'").fetchone()
    assert db.verify_secret("Quiet-harbour", row["password_hash"])
    # Another person's password is still the admin's to change.
    assert client.patch("/api/admin/users/oB", headers=root, json={"password": "Quiet-meadow"}).status_code == 200


def test_token_list_and_delete_need_an_unlocked_session(client):
    h = bearer("oA", "hA")
    token = h["Authorization"].split()[1]
    made = client.post("/api/auth/tokens", headers=h, json={"name": "n"})
    assert made.status_code == 200
    assert client.get("/api/auth/tokens", headers=h).status_code == 200
    sid = auth.decode_access_token(token)["sid"]
    auth.set_parent_lock(sid, True)
    r = client.get("/api/auth/tokens", headers=h)
    assert r.status_code == 403 and r.json()["detail"] == "Parent lock is on"
    assert client.delete(f"/api/auth/tokens/{made.json()['id']}", headers=h).status_code == 403
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM api_tokens").fetchone()[0] == 1


# --- 2: no household means no cards ---------------------------------------------------------------------------------


CARDS = [{"slug": s, "card": {"Title": s}, "tracks": []} for s in ("a", "b")]


def test_user_without_a_household_sees_no_cards_but_a_server_admin_sees_all(client):
    with get_db() as conn:
        conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hA', 'a', 0)")
    assert [c["slug"] for c in parental.filter_cards({"id": "oA", "household_id": "hA", "role": "parent"}, CARDS)] == ["a"]
    # An adult who is in no family.
    for user in ({"id": "loner", "role": "parent"}, {"id": "loner", "role": "parent", "household_id": None, "server_admin": False}):
        flt = parental.CardFilter(user)
        assert flt.active and flt.apply(CARDS) == []
        assert not flt.is_shared("a") and not flt.allows(CARDS[0])
        assert flt.shared_slugs() == set()
    with pytest.raises(Exception) as err:
        parental.check_card({"id": "loner", "role": "parent"}, CARDS[0])
    assert getattr(err.value, "status_code", None) == 404
    # The server admin without a family keeps no limit, whichever way the caller built the user.
    for user in ({"id": "root", "server_admin": True}, {"id": "root", "role": "admin"}, {"id": "root", "role": "kid"}):
        flt = parental.CardFilter(user)
        assert not flt.active and flt.apply(CARDS) == CARDS and flt.is_shared("b")
    # Taken out of every family afterwards.
    with get_db() as conn:
        conn.execute("DELETE FROM household_members WHERE user_id = 'both'")
    assert parental.filter_cards({"id": "both", "role": "parent"}, CARDS) == []


def test_library_route_gives_a_familyless_adult_nothing(client, monkeypatch):
    monkeypatch.setattr(routes_library, "build_library", lambda: [dict(c) for c in CARDS])
    r = client.get("/api/library", headers=bearer("loner", None))
    assert r.status_code == 200 and r.json()["cards"] == []
    assert len(client.get("/api/library", headers=bearer("root", None, "admin")).json()["cards"]) == 2


def test_sharing_helpers_treat_no_household_as_nothing(client):
    from backend import sharing

    with get_db() as conn:
        assert sharing.household_cards(conn, None, CARDS) == []
        assert sharing.card_visible(conn, None, "a") is False


# --- 4: sign-in abuse -------------------------------------------------------------------------------------------------


def _log_count():
    with get_db() as conn:
        return conn.execute("SELECT COUNT(*) FROM activity_logs").fetchone()[0]


def test_overlong_sign_in_fields_are_refused_before_any_write(client):
    before = _log_count()
    long_name, long_pw = "n" * 201, "p" * 1025
    for path in ("/api/auth/login", "/login"):
        for body in ({"username": long_name, "password": "x"}, {"username": "ownerA", "password": long_pw}):
            assert 400 <= client.post(path, json=body).status_code < 500
    assert client.post("/api/invites/tok/accept", json={"username": long_name, "password": "x", "pin": "1234"}).status_code == 422
    assert client.post("/api/invites/tok/accept", json={"username": "ok", "password": long_pw, "pin": "1234"}).status_code == 422
    assert _log_count() == before
    # Normal lengths still work.
    assert client.post("/api/auth/login", json={"username": "ownerA", "password": "Quiet-harbour"}).status_code == 200


def test_log_activity_clips_what_the_request_supplied(client):
    log_activity("x", username="u" * 500, client_name="c" * 500, ip_address="1" * 500)
    with get_db() as conn:
        row = conn.execute("SELECT username, client_name, ip_address FROM activity_logs ORDER BY id DESC LIMIT 1").fetchone()
    assert (len(row["username"]), len(row["client_name"]), len(row["ip_address"])) == (100, 200, 64)


@pytest.mark.parametrize("path", ["/api/auth/login", "/login"])
def test_thirty_failures_from_one_address_block_sign_in(client, path):
    for i in range(30):
        assert client.post(path, json={"username": f"nobody{i}", "password": "wrong"}).status_code == 401
    # Over the limit: refused before the password is looked at, even a right one.
    r = client.post(path, json={"username": "ownerA", "password": "Quiet-harbour"})
    assert r.status_code == 429 and "Retry-After" in r.headers
    other = "/login" if path == "/api/auth/login" else "/api/auth/login"
    # Both sign-in routes share the address count.
    assert client.post(other, json={"username": "ownerA", "password": "Quiet-harbour"}).status_code == 429


@pytest.mark.parametrize("path", ["/api/auth/login", "/login"])
def test_successful_sign_ins_do_not_count_or_reset_the_address_limit(client, path):
    for i in range(29):
        assert client.post(path, json={"username": f"nobody{i}", "password": "wrong"}).status_code == 401
    for _ in range(8):
        assert client.post(path, json={"username": "ownerA", "password": "Quiet-harbour"}).status_code == 200
    # Not reset by the successes: the 30th failure still fits, the next sign-in does not.
    assert client.post(path, json={"username": "nobody-last", "password": "wrong"}).status_code == 401
    assert client.post(path, json={"username": "ownerA", "password": "Quiet-harbour"}).status_code == 429


def test_address_limit_memory_stays_bounded(client):
    for i in range(ratelimit.MAX_KEYS + 500):
        ratelimit.AddressFailures(f"10.{i // 65536}.{(i // 256) % 256}.{i % 256}").failed()
    assert len(ratelimit._attempts) <= ratelimit.MAX_KEYS


# --- 4b: body size limit ----------------------------------------------------------------------------------------------


def test_big_bodies_are_refused_on_unauthenticated_routes_only(client):
    big = b"{" + b" " * (MAX_BODY_BYTES + 10) + b"}"
    headers = {"content-type": "application/json"}
    for path in ("/api/auth/login", "/login", "/api/invites/abc/accept", "/api/auth/switch", "/api/auth/switch-parent"):
        assert client.post(path, content=big, headers=headers).status_code == 413, path
    # Other routes and uploads are not touched.
    r = client.post("/api/admin/echo", content=big, headers=headers)
    assert r.status_code == 200 and r.json()["bytes"] == len(big)
    # A normal body still goes through.
    assert client.post("/api/auth/login", json={"username": "nobody", "password": "x"}).status_code == 401


def test_body_limit_counts_streamed_bytes_without_a_content_length():
    seen = []

    async def inner(scope, receive, send):
        body = b""
        while True:
            message = await receive()
            body += message.get("body", b"")
            if not message.get("more_body"):
                break
        seen.append(len(body))
        await send({"type": "http.response.start", "status": 200, "headers": []})
        await send({"type": "http.response.body", "body": b"ok"})

    def run(path, chunks):
        sent = []
        queue = [{"type": "http.request", "body": b"x" * 30_000, "more_body": i < chunks - 1} for i in range(chunks)]

        async def receive():
            return queue.pop(0)

        async def send(message):
            sent.append(message)

        scope = {"type": "http", "path": path, "method": "POST", "headers": []}
        asyncio.run(BodyLimitMiddleware(inner)(scope, receive, send))
        return sent[0]["status"]

    assert run("/api/auth/login", 2) == 200 and seen == [60_000]
    # Three 30 KB chunks, no Content-Length: over 64 KB once counted.
    assert run("/api/auth/login", 3) == 413
    assert run("/login", 3) == 413
    assert run("/api/invites/x/accept", 3) == 413
    # Other routes are not limited.
    assert run("/api/admin/archives/upload", 3) == 200 and seen[-1] == 90_000


# --- 7: playback sessions end with the sign-in --------------------------------------------------------------------------


def add_session(session_id, uid, sign_in_key=None):
    with get_db() as conn:
        conn.execute(
            "INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at, sign_in_key) VALUES (?, ?, 'a', 60, ?, ?)",
            (session_id, uid, time.time(), sign_in_key),
        )
        conn.execute(
            "INSERT INTO active_streams (session_id, user_id, username, card_slug, card_title, track_num, track_title, started_at, last_heartbeat_at) "
            "VALUES (?, ?, 'x', 'a', 'A', 1, 'T', 0, 0)",
            (session_id, uid),
        )


def session_ids():
    with get_db() as conn:
        return {r["session_id"] for r in conn.execute("SELECT session_id FROM abs_sessions")}


def streams_left():
    with get_db() as conn:
        return {r["session_id"] for r in conn.execute("SELECT session_id FROM active_streams")}


def sid_of(headers):
    return auth.decode_access_token(headers["Authorization"].split()[1])["sid"]


def test_abs_logout_ends_only_that_sign_ins_playback_sessions(client):
    phone = client.post("/login", json={"username": "ownerA", "password": "Quiet-harbour"}).json()["user"]
    tablet = client.post("/login", json={"username": "ownerA", "password": "Quiet-harbour"}).json()["user"]
    phone_key = auth.decode_access_token(phone["token"])["sid"]
    tablet_key = auth.decode_access_token(tablet["token"])["sid"]
    add_session("abs-phone", "oA", phone_key)
    add_session("abs-tablet", "oA", tablet_key)
    add_session("abs-old", "oA", None)  # made before sessions were tied to a sign-in
    r = client.post("/logout", headers={"Authorization": f"Bearer {phone['token']}", "x-refresh-token": phone["refreshToken"]})
    assert r.status_code == 200
    # The other device keeps playing; the public track link of the signed-out one is gone.
    assert session_ids() == {"abs-tablet", "abs-old"} and streams_left() == {"abs-tablet", "abs-old"}
    assert client.get("/public/session/abs-phone/track/1").status_code == 404


def test_web_logout_ends_that_sign_ins_playback_sessions(client):
    h = bearer("oA", "hA")
    add_session("abs-web", "oA", sid_of(h))
    add_session("abs-other", "oA", "some-other-sign-in")
    assert client.post("/api/auth/logout", headers=h).status_code == 200
    assert session_ids() == {"abs-other"}


def test_password_change_ends_playback_sessions(client):
    h = bearer("oA", "hA")
    add_session("abs-1", "oA", "k1")
    add_session("abs-b", "oB", "k2")
    r = client.post("/api/auth/password", headers=h, json={"current_password": "Quiet-harbour", "new_password": "Quiet-meadow"})
    assert r.status_code == 200, r.text
    assert session_ids() == {"abs-b"}


def test_child_app_password_removal_family_removal_and_deactivation_end_sessions(client):
    owner = bearer("oA", "hA")
    add_session("abs-kid", "kA", "k")
    assert client.put("/api/household/children/kA/app-password", headers=owner, json={"password": "Quiet-pebble"}).status_code == 200
    assert session_ids() == set()
    add_session("abs-kid", "kA", "k")
    assert client.delete("/api/household/children/kA/app-password", headers=owner).status_code == 200
    assert session_ids() == set()

    add_session("abs-both", "both", "k")
    assert client.delete("/api/household/parents/both", headers=owner).status_code == 200
    assert session_ids() == set() and streams_left() == set()

    add_session("abs-oB", "oB", "k")
    assert client.patch("/api/admin/users/oB", headers=bearer("root", None, "admin"), json={"is_active": False}).status_code == 200
    assert session_ids() == set()


def test_audiobookshelf_clients_with_a_token_get_their_own_token_back_not_a_new_credential(client):
    h = api_token("oA")
    token = h["Authorization"].split()[1]
    r = client.post("/api/authorize", headers=h)
    assert r.status_code == 200
    user = r.json()["user"]
    assert user["token"] == user["accessToken"] == user["refreshToken"] == token
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM api_tokens").fetchone()[0] == 1


def test_api_token_cannot_accept_an_invite(client):
    owner = bearer("oA", "hA")
    link = client.post("/api/household/invites", headers=owner).json()
    token = link.get("token") or link["url"].rsplit("/", 1)[-1]
    r = client.post(f"/api/invites/{token}/accept", headers=api_token("loner"), json={})
    assert r.status_code == 403 and r.json()["detail"] == TOKEN_REFUSED
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM household_members WHERE user_id = 'loner'").fetchone()[0] == 0
