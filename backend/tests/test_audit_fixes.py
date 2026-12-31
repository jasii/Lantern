"""Hardening from the audit: removed parents, app-password sessions, password change, API token scope and expiry,
forwarded headers, security headers.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_audit_fixes.py
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import time

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import auth, config, db, ratelimit
from backend import routes_abs, routes_auth, routes_children, routes_family, routes_households, routes_streams
from backend.db import get_db, hash_secret
from backend.security_headers import SecurityHeadersMiddleware


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("password1"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


def bearer(uid, hid, role="parent", **extra):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', role, household_id=hid, **extra)}"}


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
        for hid, uid, role in (
            ("hA", "oA", "owner"), ("hA", "both", "parent"), ("hA", "kA", "kid"), ("hB", "oB", "owner"), ("hB", "both", "parent"),
        ):
            join(conn, hid, uid, role)
    app = FastAPI()
    for r in (
        routes_auth.router, routes_family.router, routes_family.household_router, routes_households.router,
        routes_children.router, routes_streams.router, routes_abs.router,
    ):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def device(uid, hid):
    with get_db() as conn:
        did, _, _ = routes_family.create_home_device(conn, hid, uid, "Tablet")
    return did


def device_ids():
    with get_db() as conn:
        return {r["id"] for r in conn.execute("SELECT id FROM family_devices")}


# --- removed parents ---------------------------------------------------------------------------------------------


def test_removing_a_parent_ends_their_devices_in_that_family_only(client):
    a, b, other = device("both", "hA"), device("both", "hB"), device("oA", "hA")
    old = bearer("both", "hA")
    assert client.get("/api/auth/me", headers=old).status_code == 200
    r = client.delete("/api/household/parents/both", headers=bearer("oA", "hA"))
    assert r.status_code == 200, r.text
    assert device_ids() == {b, other}
    # Their sign-in tied to the family is over too.
    assert client.get("/api/auth/me", headers=old).status_code == 401
    # A later sign-in works again (they are still in family B).
    time.sleep(1.1)
    assert client.get("/api/auth/me", headers=bearer("both", "hB")).status_code == 200


def test_owner_removing_a_parent_through_the_user_list_ends_their_devices(client):
    a = device("both", "hA")
    r = client.delete("/api/admin/users/both", headers=bearer("oA", "hA"))
    assert r.status_code == 200, r.text
    assert a not in device_ids()


def test_deactivating_or_deleting_an_account_ends_its_devices_everywhere(client):
    a, b = device("both", "hA"), device("both", "hB")
    r = client.patch("/api/admin/users/both", json={"is_active": False}, headers=bearer("root", None, "admin"))
    assert r.status_code == 200, r.text
    assert not ({a, b} & device_ids())
    c = device("oB", "hB")
    assert client.delete("/api/admin/users/both", headers=bearer("root", None, "admin")).status_code == 200
    assert c in device_ids()


# --- app password ------------------------------------------------------------------------------------------------


def test_changing_the_app_password_ends_app_sessions_but_not_the_tablet(client):
    parent = bearer("oA", "hA")
    assert client.put("/api/household/children/kA/app-password", json={"password": "First-harbour"}, headers=parent).status_code == 200
    login = client.post("/login", json={"username": "Bo", "password": "First-harbour"})
    assert login.status_code == 200, login.text
    abs_token = login.json()["user"]["token"]
    abs_auth = {"Authorization": f"Bearer {abs_token}"}
    assert client.post("/api/authorize", headers=abs_auth).status_code == 200
    with get_db() as conn:
        conn.execute("INSERT INTO abs_sessions (session_id, user_id, card_slug, duration_sec, created_at) VALUES ('s1', 'kA', 'x', 1, ?)", (time.time(),))
    tablet = bearer("kA", "hA", "kid")
    assert client.get("/api/auth/me", headers=tablet).status_code == 200

    assert client.put("/api/household/children/kA/app-password", json={"password": "Second-harbour"}, headers=parent).status_code == 200
    assert client.post("/api/authorize", headers=abs_auth).status_code == 401
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM abs_sessions WHERE user_id = 'kA'").fetchone()["n"] == 0
    assert client.get("/api/auth/me", headers=tablet).status_code == 200
    # The new password signs in again, deleting it ends that sign-in as well.
    again = client.post("/login", json={"username": "Bo", "password": "Second-harbour"}).json()["user"]["token"]
    assert client.post("/api/authorize", headers={"Authorization": f"Bearer {again}"}).status_code == 200
    assert client.delete("/api/household/children/kA/app-password", headers=parent).status_code == 200
    assert client.post("/api/authorize", headers={"Authorization": f"Bearer {again}"}).status_code == 401
    assert client.get("/api/auth/me", headers=tablet).status_code == 200


# --- changing the password ---------------------------------------------------------------------------------------


def change(http, headers, current="password1", new="Brand-new-pass", **extra):
    return http.post("/api/auth/password", json={"current_password": current, "new_password": new, **extra}, headers=headers)


def test_password_change_keeps_the_caller_and_ends_other_sessions(client):
    here, there = bearer("oA", "hA"), bearer("oA", "hA")
    with get_db() as conn:
        conn.execute("INSERT INTO api_tokens (id, user_id, name, token_hash, created_at) VALUES ('t', 'oA', 'n', 'h', 0)")
    r = change(client, here, client="app")
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["ok"] is True and body["token"] and body["refreshToken"]
    assert client.get("/api/auth/me", headers=there).status_code == 401
    assert client.get("/api/auth/me", headers=here).status_code == 401
    assert client.get("/api/auth/me", headers={"Authorization": f"Bearer {body['token']}"}).status_code == 200
    assert auth.decode_refresh_token(body["refreshToken"])["sid"] == auth.decode_access_token(body["token"])["sid"]
    assert client.post("/api/auth/login", json={"username": "ownerA", "password": "Brand-new-pass"}).status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM api_tokens WHERE id = 't'").fetchone()["n"] == 1


def test_password_change_on_the_web_sets_a_cookie(client):
    r = change(client, bearer("oA", "hA"))
    assert r.status_code == 200 and r.json() == {"ok": True}
    assert "lantern_session" in r.cookies or "lantern_session=" in r.headers.get("set-cookie", "")


@pytest.mark.parametrize(
    ("password", "said"), [("quiet-harbour", "a capital letter"), ("QuietHarbour7", "a special character"), ("Password1!", "too common")]
)
def test_every_way_to_set_a_password_follows_the_rule(client, password, said):
    root, owner = bearer("root", None), bearer("oA", "hA")
    answers = [
        change(client, owner, new=password),
        client.post("/api/admin/users", json={"username": "newadmin", "password": password, "role": "admin"}, headers=root),
        client.patch("/api/admin/users/oB", json={"password": password}, headers=root),
        client.post("/api/admin/households", json={"name": "N", "owner": {"username": "newo", "password": password, "pin": "1234"}}, headers=root),
        client.put("/api/household/children/kA/app-password", json={"password": password}, headers=owner),
    ]
    for r in answers:
        assert r.status_code == 400 and said in r.json()["detail"], r.json()


def test_a_password_with_the_name_in_it_is_refused(client):
    root, owner = bearer("root", None), bearer("oA", "hA")
    name = "name used to sign in"
    assert name in change(client, owner, new="My-OwnerA-1").json()["detail"]
    # Editing an account: the name it has, or the one it is given at the same time.
    assert name in client.patch("/api/admin/users/oB", json={"password": "My-OwnerB-1"}, headers=root).json()["detail"]
    r = client.patch("/api/admin/users/oB", json={"username": "Harriet", "password": "My-harriet-1"}, headers=root)
    assert r.status_code == 400 and name in r.json()["detail"]
    assert client.patch("/api/admin/users/oB", json={"username": "Harriet", "password": "My-OwnerB-1"}, headers=root).status_code == 200


def test_password_change_refusals(client):
    assert change(client, bearer("oA", "hA"), current="nope-nope").status_code == 403
    assert change(client, bearer("oA", "hA"), current="nope-nope").json()["detail"] == "That current password is not right."
    assert change(client, bearer("oA", "hA"), new="short").status_code == 400
    assert change(client, bearer("oA", "hA"), new="password1").status_code == 400
    assert change(client, bearer("kA", "hA", "kid")).status_code == 403
    token = client.post("/api/auth/tokens", json={"name": "t"}, headers=bearer("oA", "hA")).json()["token"]
    assert change(client, {"Authorization": f"Bearer {token}"}).status_code == 403
    ratelimit._attempts.clear()
    for _ in range(5):
        change(client, bearer("oA", "hA"), current="wrong-wrong")
    assert change(client, bearer("oA", "hA"), current="wrong-wrong").status_code == 429


# --- API tokens ------------------------------------------------------------------------------------------------


def make_token(client, **body):
    r = client.post("/api/auth/tokens", json={"name": "t", **body}, headers=bearer("root", None, "admin"))
    assert r.status_code == 200, r.text
    return r.json()


def test_old_style_token_request_is_full_and_never_expires(client):
    made = make_token(client)
    assert made["scope"] == "full" and made["expires_at"] is None
    listed = client.get("/api/auth/tokens", headers=bearer("root", None, "admin")).json()["tokens"]
    assert listed[0]["scope"] == "full" and listed[0]["expires_at"] is None and set(listed[0]) >= {"id", "name", "last_used_at", "created_at"}


def test_token_scope_limits_where_it_works(client):
    mcp, full = make_token(client, scope="mcp"), make_token(client)
    assert client.get("/api/auth/me", headers={"Authorization": f"Bearer {mcp['token']}"}).status_code == 403
    assert client.get("/api/auth/me", headers={"Authorization": f"Bearer {full['token']}"}).status_code == 200
    assert auth.token_scope_allows("mcp", "/mcp") and auth.token_scope_allows("mcp", "/mcp/x")
    assert not auth.token_scope_allows("mcp", "/mcpless") and not auth.token_scope_allows("mcp", "/api/auth/me")
    assert not auth.token_scope_allows("queue", "/api/queue")


def test_expired_token_is_refused_and_bad_values_rejected(client):
    made = make_token(client, expires_days=30)
    assert abs(made["expires_at"] - (time.time() + 30 * 86400)) < 5
    with get_db() as conn:
        conn.execute("UPDATE api_tokens SET expires_at = ? WHERE id = ?", (time.time() - 1, made["id"]))
    assert client.get("/api/auth/me", headers={"Authorization": f"Bearer {made['token']}"}).status_code == 401
    for bad in ({"expires_days": 0}, {"expires_days": 4000}, {"scope": "everything"}):
        r = client.post("/api/auth/tokens", json={"name": "t", **bad}, headers=bearer("root", None, "admin"))
        assert r.status_code == 400 and isinstance(r.json()["detail"], str)


def test_a_token_cannot_make_tokens(client):
    made = make_token(client)
    r = client.post("/api/auth/tokens", json={"name": "x"}, headers={"Authorization": f"Bearer {made['token']}"})
    assert r.status_code == 403


# --- account validation -----------------------------------------------------------------------------------------


def test_admin_account_validation_gives_plain_sentences(client):
    root = bearer("root", None, "admin")
    for body, text in (
        ({"username": "x", "password": "Quiet-harbour", "role": "admin"}, "Username"),
        ({"username": "newadmin", "password": "short", "role": "admin"}, "Password"),
        ({"username": "newadmin", "password": "Quiet-harbour", "role": "admin", "parent_pin": "12"}, "PIN"),
    ):
        r = client.post("/api/admin/users", json=body, headers=root)
        assert r.status_code == 400 and text in r.json()["detail"], r.text
    assert client.patch("/api/admin/users/oA", json={"parent_pin": "ab12"}, headers=root).status_code == 400
    assert client.patch("/api/admin/users/oA", json={"password": "tiny"}, headers=root).status_code == 400


# --- client address and forwarded headers ------------------------------------------------------------------------


def test_forwarded_headers_only_count_from_trusted_proxies():
    default = config.parse_trusted_proxies("")
    assert [str(n) for n in default] == ["127.0.0.1/32", "::1/128", "172.16.0.0/12"]
    assert config.parse_trusted_proxies("10.0.0.0/8, bogus ,192.168.1.5") == [
        config.ipaddress.ip_network("10.0.0.0/8"), config.ipaddress.ip_network("192.168.1.5/32")
    ]
    ip = auth.client_ip_from
    assert ip("203.0.113.9", "1.2.3.4", None) == "203.0.113.9"
    assert ip("172.18.0.2", "9.9.9.9, 198.51.100.7", None) == "198.51.100.7"
    # The right-most entry that is not itself a trusted proxy.
    assert ip("172.18.0.2", "6.6.6.6, 198.51.100.7, 172.17.0.3", None) == "198.51.100.7"
    assert ip("172.18.0.2", "garbage, 198.51.100.7", None) == "198.51.100.7"
    assert ip("172.18.0.2", None, "198.51.100.8") == "198.51.100.8"
    assert ip("172.18.0.2", None, None) == "172.18.0.2"
    assert auth.forwarded_https("172.18.0.2", "https") and not auth.forwarded_https("203.0.113.9", "https")


def test_one_warning_per_untrusted_peer(caplog):
    auth._warned_peers.clear()
    with caplog.at_level("WARNING", logger="lantern.auth"):
        for _ in range(3):
            auth.warn_untrusted_forwarding("203.0.113.9", {"x-forwarded-for": "1.1.1.1"})
        auth.warn_untrusted_forwarding("203.0.113.10", {})
    assert len([r for r in caplog.records if "203.0.113.9" in r.getMessage()]) == 1
    assert not any("203.0.113.10" in r.getMessage() for r in caplog.records)


# --- security headers ---------------------------------------------------------------------------------------------


def test_security_headers_never_override_and_hsts_only_on_https():
    from fastapi.responses import PlainTextResponse, StreamingResponse

    app = FastAPI()
    app.add_middleware(SecurityHeadersMiddleware)

    @app.get("/plain")
    def plain():
        return PlainTextResponse("ok", headers={"Content-Security-Policy": "sandbox"})

    @app.get("/stream")
    def stream():
        return StreamingResponse(iter([b"a", b"b"]), media_type="text/event-stream")

    c = TestClient(app)
    r = c.get("/plain")
    assert r.headers["content-security-policy"] == "sandbox"
    assert r.headers["x-frame-options"] == "DENY" and r.headers["x-content-type-options"] == "nosniff"
    assert "strict-transport-security" not in r.headers
    r = c.get("/stream")
    assert "frame-ancestors 'none'" in r.headers["content-security-policy"] and r.text == "ab"
    assert "strict-transport-security" in TestClient(app, base_url="https://lantern.test").get("/plain").headers


def test_api_docs_are_off():
    from backend.main import app

    c = TestClient(app)
    for path in ("/docs", "/redoc", "/openapi.json"):
        r = c.get(path)
        assert r.status_code == 404 and "swagger" not in r.text.lower() and "paths" not in r.text


def test_the_containers_own_gateway_is_trusted_by_default(monkeypatch, tmp_path):
    routes = tmp_path / "route"
    routes.write_text(
        "Iface\tDestination\tGateway\tFlags\n"
        "eth0\t00000000\t01D0A8C0\t0003\n"
        "eth0\t00D0A8C0\t00000000\t0001\n"
    )
    monkeypatch.setattr(config.Path, "exists", lambda self: True)
    assert config.docker_gateway(str(routes)) == "192.168.208.1"
    monkeypatch.setattr(config, "docker_gateway", lambda: "192.168.208.1")
    assert any(str(n) == "192.168.208.1/32" for n in config.parse_trusted_proxies(""))
    assert [str(n) for n in config.parse_trusted_proxies("10.0.0.1")] == ["10.0.0.1/32"]
