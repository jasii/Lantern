"""Home devices, profiles, switching with a PIN and the parent unlock, per household.

Cookie path for browsers, X-Lantern-Family header for the app.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import auth, db, households, ratelimit, routes_abs, routes_auth, routes_family
from backend.db import get_db, hash_secret

HEADER = "X-Lantern-Family"


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False, avatar=None):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin, avatar, color) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?, ?, '#abc')",
        (uid, name, hash_secret("pw"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0, avatar),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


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
        for hid, owner in (("hA", "oA"), ("hB", "oB")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, ?, 0)", (hid, f"{hid} family", "root"))
        # Household A: owner, parent, a child without a PIN and a child with one. B: owner, parent, one child.
        add_user(conn, "oA", "Zed owner", pin="1111")
        add_user(conn, "pA", "Amy parent", pin="2222")
        add_user(conn, "kA", "Bo", "kid", avatar="fox")
        add_user(conn, "kA2", "Al", "kid", pin="3333")
        add_user(conn, "oB", "ownerB", pin="5555")
        add_user(conn, "pB", "parentB", pin="6666")
        add_user(conn, "kB", "kidB", "kid")
        # One adult who belongs to both households.
        add_user(conn, "both", "both", pin="7777")
        for hid, uid, role in (
            ("hA", "oA", "owner"), ("hA", "pA", "parent"), ("hA", "kA", "kid"), ("hA", "kA2", "kid"), ("hA", "both", "parent"),
            ("hB", "oB", "owner"), ("hB", "pB", "parent"), ("hB", "kB", "kid"), ("hB", "both", "parent"),
        ):
            join(conn, hid, uid, role)
        conn.execute("UPDATE households SET owner_id = 'oA' WHERE id = 'hA'")
        conn.execute("UPDATE households SET owner_id = 'oB' WHERE id = 'hB'")
    app = FastAPI()
    for r in (routes_auth.router, routes_family.router, routes_family.household_router, routes_abs.router):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def bearer(uid, hid, name="x"):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, name, 'parent', household_id=hid)}"}


def make_app_device(client, uid="oA", hid="hA"):
    r = client.post("/api/auth/family-device", json={"pin": {"oA": "1111", "oB": "5555"}[uid], "client": "app"}, headers=bearer(uid, hid))
    assert r.status_code == 200, r.text
    client.cookies.clear()
    return r.json()["deviceToken"], r.json()["id"]


# --- creating a device ------------------------------------------------------------------------


def test_browser_never_gets_token_in_body(client):
    r = client.post("/api/auth/family-device", json={"pin": "1111"}, headers=bearer("oA", "hA"))
    assert r.status_code == 200
    assert "deviceToken" not in r.json()
    assert r.json()["householdId"] == "hA"
    assert "lantern_family" in r.cookies


def test_only_hash_is_stored_and_tied_to_household(client):
    token, _ = make_app_device(client)
    with get_db() as conn:
        rows = [(r["token_hash"], r["household_id"]) for r in conn.execute("SELECT token_hash, household_id FROM family_devices")]
    assert rows == [(routes_family._hash(token), "hA")]
    assert token not in rows[0]


def test_pin_not_needed_right_after_password_sign_in(client):
    r = client.post("/api/auth/family-device", json={}, headers=bearer("pA", "hA"))
    assert r.status_code == 200 and r.json()["householdId"] == "hA"


def test_pin_required_for_an_older_session(client, monkeypatch):
    monkeypatch.setattr(routes_family, "FRESH_SESSION_SECONDS", -1)
    assert client.post("/api/auth/family-device", json={}, headers=bearer("pA", "hA")).status_code == 403
    assert client.post("/api/auth/family-device", json={"pin": "0000"}, headers=bearer("pA", "hA")).status_code == 403
    assert client.post("/api/auth/family-device", json={"pin": "2222"}, headers=bearer("pA", "hA")).status_code == 200


def test_wrong_pin_refused_even_when_fresh(client):
    assert client.post("/api/auth/family-device", json={"pin": "0000"}, headers=bearer("pA", "hA")).status_code == 403


def test_children_and_strangers_cannot_make_a_device(client):
    assert client.post("/api/auth/family-device", json={"pin": "1111"}, headers=bearer("kA", "hA")).status_code == 403
    assert client.post("/api/auth/family-device", json={"pin": "1111"}).status_code == 401
    # Someone else's PIN is no use, and an adult can't use another household's claim.
    assert client.post("/api/auth/family-device", json={"pin": "5555"}, headers=bearer("oA", "hA")).status_code == 403
    # A claim for a household the adult isn't in falls back to their own, never to B.
    r = client.post("/api/auth/family-device", json={"pin": "1111"}, headers=bearer("oA", "hB"))
    assert r.status_code == 200 and r.json()["householdId"] == "hA"


def test_device_in_the_adults_active_household(client):
    r = client.post("/api/auth/family-device", json={"pin": "7777", "client": "app"}, headers=bearer("both", "hB"))
    assert r.json()["householdId"] == "hB"
    r2 = client.post("/api/auth/family-device", json={"pin": "7777", "client": "app"}, headers=bearer("both", "hA"))
    assert r2.json()["householdId"] == "hA"


# --- profiles, kids, switching ----------------------------------------------------------------


def test_header_works_for_status_profiles_kids_switch_parent(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    assert client.get("/api/auth/family-device/status", headers=h).json() == {"enabled": True}
    kids = client.get("/api/auth/family-device/kids", headers=h)
    assert kids.status_code == 200 and [k["id"] for k in kids.json()["kids"]] == ["kA2", "kA"]
    sw = client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h)
    assert sw.status_code == 200 and sw.json()["token"] and sw.json()["user"]["role"] == "kid"
    assert auth.decode_access_token(sw.json()["token"])["household_id"] == "hA"
    sp = client.post("/api/auth/switch-parent", json={"pin": "2222"}, headers=h)
    assert sp.status_code == 200 and sp.json()["user"]["id"] == "pA" and sp.json()["user"]["role"] == "parent"
    bad = client.post("/api/auth/switch-parent", json={"pin": "0000"}, headers=h)
    assert bad.status_code == 403


def test_profiles_shape_and_order(client):
    token, _ = make_app_device(client)
    r = client.get("/api/auth/profiles", headers={HEADER: token})
    assert r.status_code == 200
    profiles = r.json()["profiles"]
    assert [p["id"] for p in profiles] == ["pA", "both", "oA", "kA2", "kA"]
    assert [p["role"] for p in profiles] == ["parent", "parent", "owner", "kid", "kid"]
    kid = profiles[-1]
    assert kid == {"id": "kA", "username": "Bo", "role": "kid", "avatar": "fox", "color": "#abc", "avatarUrl": None, "hasPin": False}
    assert profiles[3]["hasPin"] is True and profiles[0]["hasPin"] is True
    assert all(set(p) == {"id", "username", "role", "avatar", "color", "avatarUrl", "hasPin"} for p in profiles)


def test_switch_pin_rules(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    # Child without a PIN: straight in.
    assert client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h).status_code == 200
    # Child with a PIN, and adults: PIN needed, and must be right.
    assert client.post("/api/auth/switch", json={"user_id": "kA2"}, headers=h).status_code == 403
    assert client.post("/api/auth/switch", json={"user_id": "kA2", "pin": "0000"}, headers=h).status_code == 403
    assert client.post("/api/auth/switch", json={"user_id": "kA2", "pin": "3333"}, headers=h).status_code == 200
    assert client.post("/api/auth/switch", json={"user_id": "oA"}, headers=h).status_code == 403
    ok = client.post("/api/auth/switch", json={"user_id": "oA", "pin": "1111"}, headers=h)
    assert ok.status_code == 200 and ok.json()["user"]["role"] == "parent"
    assert auth.decode_access_token(ok.json()["token"])["household_id"] == "hA"


def test_switch_blocked_while_locked(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    session = client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h).json()["token"]
    client.cookies.clear()
    assert client.post("/api/auth/lock", headers={"Authorization": f"Bearer {session}"}).status_code == 200
    assert client.post("/api/auth/switch", json={"user_id": "kA"}, headers={**h, "Authorization": f"Bearer {session}"}).status_code == 403


def test_no_or_wrong_header_fails(client):
    assert client.get("/api/auth/family-device/kids").status_code == 401
    assert client.get("/api/auth/profiles").status_code == 401
    assert client.get("/api/auth/family-device/kids", headers={HEADER: "nope"}).status_code == 401
    assert client.get("/api/auth/family-device/status", headers={HEADER: "nope"}).json() == {"enabled": False}


def test_revoked_device_fails_with_header(client):
    token, device_id = make_app_device(client)
    h = {HEADER: token}
    assert client.get("/api/auth/family-device/kids", headers=h).status_code == 200
    assert client.delete(f"/api/auth/family-devices/{device_id}", headers=bearer("root", None)).status_code == 200
    assert client.get("/api/auth/family-device/kids", headers=h).status_code == 401
    assert client.post("/api/auth/switch", json={"user_id": "kA"}, headers=h).status_code == 401
    assert client.get("/api/auth/family-device/status", headers=h).json() == {"enabled": False}


# --- isolation --------------------------------------------------------------------------------


def test_device_of_a_cannot_see_or_switch_to_b(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    ids = {p["id"] for p in client.get("/api/auth/profiles", headers=h).json()["profiles"]}
    assert ids == {"oA", "pA", "kA", "kA2", "both"}
    kids = {k["id"] for k in client.get("/api/auth/family-device/kids", headers=h).json()["kids"]}
    assert kids == {"kA", "kA2"}
    for target, pin in (("kB", None), ("oB", "5555"), ("pB", "6666"), ("root", "9999"), ("nobody", None)):
        r = client.post("/api/auth/switch", json={"user_id": target, "pin": pin}, headers=h)
        assert r.status_code == 404, target
    # Another household's PINs are no use through switch-parent either.
    assert client.post("/api/auth/switch-parent", json={"pin": "5555"}, headers=h).status_code == 403
    assert client.post("/api/auth/switch-parent", json={"pin": "6666"}, headers=h).status_code == 403
    # The adult who is in both is a member of A, so they can enter A.
    assert client.post("/api/auth/switch", json={"user_id": "both", "pin": "7777"}, headers=h).status_code == 200


def test_device_of_b_sees_only_b(client):
    token, _ = make_app_device(client, "oB", "hB")
    ids = {p["id"] for p in client.get("/api/auth/profiles", headers={HEADER: token}).json()["profiles"]}
    assert ids == {"oB", "pB", "kB", "both"}
    assert client.post("/api/auth/switch", json={"user_id": "kA"}, headers={HEADER: token}).status_code == 404


def test_parent_unlock_uses_the_childs_household(client):
    token, _ = make_app_device(client)
    session = client.post("/api/auth/switch", json={"user_id": "kA"}, headers={HEADER: token}).json()["token"]
    client.cookies.clear()
    kid = {"Authorization": f"Bearer {session}"}
    assert client.post("/api/auth/lock", headers=kid).status_code == 200
    assert client.get("/api/auth/me", headers=kid).json()["user"]["locked"] is True
    # B's adults, the server admin and the child's own PIN: none unlock it.
    for pin in ("5555", "6666", "9999", "3333"):
        assert client.post("/api/auth/parent-unlock", json={"pin": pin}, headers=kid).status_code == 403, pin
    assert client.get("/api/auth/me", headers=kid).json()["user"]["locked"] is True
    # Any adult of household A does: owner, parent, and the shared adult.
    assert client.post("/api/auth/parent-unlock", json={"pin": "2222"}, headers=kid).json() == {"unlocked": True}
    assert client.get("/api/auth/me", headers=kid).json()["user"]["locked"] is False
    assert client.post("/api/auth/lock", headers=kid).status_code == 200
    assert client.post("/api/auth/verify-pin", json={"pin": "1111"}, headers=kid).status_code == 200
    assert client.post("/api/auth/lock", headers=kid).status_code == 200
    assert client.post("/api/auth/verify-pin", json={"pin": "7777"}, headers=kid).status_code == 200


def test_verify_pin_ignores_other_households_and_kids_own_pin(client):
    kid = bearer("kA2", "hA")
    assert client.post("/api/auth/verify-pin", json={"pin": "3333"}, headers=kid).status_code == 403
    assert client.post("/api/auth/verify-pin", json={"pin": "5555"}, headers=kid).status_code == 403
    assert client.post("/api/auth/verify-pin", json={"pin": "1111"}, headers=kid).status_code == 200


def test_can_lock_needs_an_adult_pin_in_the_household(client):
    assert client.get("/api/auth/me", headers=bearer("kA", "hA")).json()["user"]["canLock"] is True
    with get_db() as conn:
        conn.execute("UPDATE users SET parent_pin_hash = NULL WHERE id IN ('oA', 'pA', 'both')")
    assert client.get("/api/auth/me", headers=bearer("kA", "hA")).json()["user"]["canLock"] is False
    # The server admin's PIN in another household doesn't count.
    assert client.get("/api/auth/me", headers=bearer("kB", "hB")).json()["user"]["canLock"] is True


def test_webauthn_unlock_options_only_list_household_adults(client):
    with get_db() as conn:
        for uid in ("pA", "pB", "root"):
            conn.execute(
                "INSERT INTO webauthn_credentials (id, user_id, credential_id, public_key, sign_count, device_name, created_at) "
                "VALUES (?, ?, ?, 'cHVi', 0, 'x', 0)",
                (f"wa-{uid}", uid, f"AAAA{uid}"),
            )
    with get_db() as conn:
        rows = routes_auth._household_credentials(conn, {"id": "kA", "household_id": "hA", "household_role": "kid"})
    assert [r["user_id"] for r in rows] == ["pA"]
    with get_db() as conn:
        rows = routes_auth._household_credentials(conn, {"id": "kB", "household_id": "hB", "household_role": "kid"})
    assert [r["user_id"] for r in rows] == ["pB"]


# --- rate limits ------------------------------------------------------------------------------


def test_switch_pin_limited_per_profile(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    for _ in range(5):
        assert client.post("/api/auth/switch", json={"user_id": "oA", "pin": "0000"}, headers=h).status_code == 403
    assert client.post("/api/auth/switch", json={"user_id": "oA", "pin": "1111"}, headers=h).status_code == 429
    # Another profile on the same device is not locked out by that one.
    assert client.post("/api/auth/switch", json={"user_id": "pA", "pin": "2222"}, headers=h).status_code == 200


def test_switch_pin_limited_per_device(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    for uid in ("oA", "pA"):
        for _ in range(5):
            assert client.post("/api/auth/switch", json={"user_id": uid, "pin": "0000"}, headers=h).status_code == 403
    assert client.post("/api/auth/switch", json={"user_id": "kA2", "pin": "3333"}, headers=h).status_code == 429
    # A second device is counted separately.
    other = client.post("/api/auth/family-device", json={"client": "app"}, headers=bearer("both", "hA")).json()["deviceToken"]
    assert client.post("/api/auth/switch", json={"user_id": "kA2", "pin": "3333"}, headers={HEADER: other}).status_code == 200


def test_switch_parent_limited(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    for _ in range(10):
        assert client.post("/api/auth/switch-parent", json={"pin": "0000"}, headers=h).status_code == 403
    assert client.post("/api/auth/switch-parent", json={"pin": "1111"}, headers=h).status_code == 429


def test_parent_unlock_limited(client):
    kid = bearer("kA", "hA")
    for _ in range(5):
        assert client.post("/api/auth/parent-unlock", json={"pin": "0000"}, headers=kid).status_code == 403
    assert client.post("/api/auth/parent-unlock", json={"pin": "1111"}, headers=kid).status_code == 429


def test_parent_unlock_limited_per_household_across_children(client):
    for kid in ("kA", "kA2"):
        for _ in range(5):
            client.post("/api/auth/parent-unlock", json={"pin": "0000"}, headers=bearer(kid, "hA"))
    # A third person in the same household has used up the shared household allowance (15).
    for _ in range(5):
        client.post("/api/auth/parent-unlock", json={"pin": "0000"}, headers=bearer("pA", "hA"))
    with get_db() as conn:
        add_user(conn, "kA3", "Cy", "kid")
        join(conn, "hA", "kA3", "kid")
    assert client.post("/api/auth/parent-unlock", json={"pin": "1111"}, headers=bearer("kA3", "hA")).status_code == 429
    # Household B is untouched.
    assert client.post("/api/auth/parent-unlock", json={"pin": "5555"}, headers=bearer("kB", "hB")).status_code == 200


# --- app sign-in creates the device -----------------------------------------------------------


def test_app_login_creates_a_device_once(client):
    r = client.post("/api/auth/login", json={"username": "Zed owner", "password": "pw", "client": "app", "device_name": "Kitchen TV"})
    assert r.status_code == 200, r.text
    body = r.json()
    token = body["deviceToken"]
    assert body["device"]["created"] is True and body["device"]["householdId"] == "hA" and body["device"]["name"] == "Kitchen TV"
    assert client.get("/api/auth/profiles", headers={HEADER: token}).status_code == 200
    # Signing in again from the same device does not make a second one, and does not return a token.
    client.cookies.clear()
    again = client.post(
        "/api/auth/login", json={"username": "Zed owner", "password": "pw", "client": "app"}, headers={HEADER: token}
    ).json()
    assert "deviceToken" not in again and again["device"]["created"] is False
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM family_devices").fetchone()["n"] == 1


def test_login_without_app_client_makes_no_device(client):
    r = client.post("/api/auth/login", json={"username": "Zed owner", "password": "pw"})
    assert r.status_code == 200 and "deviceToken" not in r.json()
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM family_devices").fetchone()["n"] == 0


def test_app_login_with_two_households_waits_for_the_choice(client):
    r = client.post("/api/auth/login", json={"username": "both", "password": "pw", "client": "app"})
    body = r.json()
    assert body["needsHousehold"] is True and "deviceToken" not in body
    session = {"Authorization": f"Bearer {body['token']}"}
    picked = client.post("/api/auth/household", json={"id": "hB", "client": "app"}, headers=session).json()
    assert picked["device"]["householdId"] == "hB" and picked["deviceToken"]
    ids = {p["id"] for p in client.get("/api/auth/profiles", headers={HEADER: picked["deviceToken"]}).json()["profiles"]}
    assert ids == {"oB", "pB", "kB", "both"}
    # Choosing the same household again from this device adds nothing; another household replaces the token.
    same = client.post("/api/auth/household", json={"id": "hB", "client": "app"}, headers={**session, HEADER: picked["deviceToken"]}).json()
    assert "deviceToken" not in same
    other = client.post("/api/auth/household", json={"id": "hA", "client": "app"}, headers={**session, HEADER: picked["deviceToken"]}).json()
    assert other["device"]["householdId"] == "hA" and other["deviceToken"] != picked["deviceToken"]
    # The web choice never makes a device.
    plain = client.post("/api/auth/household", json={"id": "hA"}, headers=session).json()
    assert "deviceToken" not in plain


def test_children_cannot_password_sign_in(client):
    for body in ({"username": "Bo", "password": "pw", "client": "app"}, {"username": "Bo", "password": "pw"}):
        r = client.post("/api/auth/login", json=body)
        assert r.status_code == 403
    assert client.post("/api/auth/login", json={"username": "Bo", "password": "wrong"}).status_code == 401
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM family_devices").fetchone()["n"] == 0


def test_abs_login_refuses_children_and_sets_household(client):
    # A child has no password of their own here: without an app password set by a parent, nothing works.
    refused = client.post("/login", json={"username": "Bo", "password": "pw"})
    assert refused.status_code == 401 and refused.json()["detail"] == "Invalid username or password"
    assert client.post("/login", json={"username": "Bo", "password": "wrong"}).status_code == 401
    ok = client.post("/login", json={"username": "Zed owner", "password": "pw"})
    assert ok.status_code == 200, ok.text
    claims = auth.decode_access_token(ok.json()["user"]["token"])
    assert claims["household_id"] == "hA"


# --- the owner's devices ----------------------------------------------------------------------


def test_owner_lists_and_revokes_only_own_households_devices(client):
    a_token, a_id = make_app_device(client)
    b_token, b_id = make_app_device(client, "oB", "hB")
    owner = bearer("oA", "hA")
    listed = client.get("/api/household/devices", headers=owner).json()["devices"]
    assert [d["id"] for d in listed] == [a_id]
    assert client.delete(f"/api/household/devices/{b_id}", headers=owner).status_code == 404
    assert client.get("/api/auth/profiles", headers={HEADER: b_token}).status_code == 200
    assert client.delete(f"/api/household/devices/{a_id}", headers=owner).status_code == 200
    assert client.get("/api/auth/profiles", headers={HEADER: a_token}).status_code == 401


def test_parents_and_children_cannot_manage_devices(client):
    _, a_id = make_app_device(client)
    for who in ("pA", "kA"):
        assert client.get("/api/household/devices", headers=bearer(who, "hA")).status_code == 403
        assert client.delete(f"/api/household/devices/{a_id}", headers=bearer(who, "hA")).status_code == 403
    assert client.get("/api/household/devices").status_code == 401


def test_server_admin_lists_all_devices(client):
    _, a_id = make_app_device(client)
    _, b_id = make_app_device(client, "oB", "hB")
    r = client.get("/api/auth/family-devices", headers=bearer("root", None))
    assert r.status_code == 200
    assert {d["id"]: d["household_id"] for d in r.json()["devices"]} == {a_id: "hA", b_id: "hB"}
    assert client.get("/api/auth/family-devices", headers=bearer("oA", "hA")).status_code == 403


# --- migration --------------------------------------------------------------------------------


def test_existing_devices_move_to_the_migrated_household(client):
    with get_db() as conn:
        conn.execute(
            "INSERT INTO family_devices (id, token_hash, name, created_by, created_at, household_id) VALUES ('old1', 'h1', 'Old', 'pA', 0, NULL)"
        )
        conn.execute(
            "INSERT INTO family_devices (id, token_hash, name, created_by, created_at, household_id) VALUES ('old2', 'h2', 'Old', 'gone', 0, NULL)"
        )
        households.init_family_devices(conn)
        rows = {r["id"]: r["household_id"] for r in conn.execute("SELECT id, household_id FROM family_devices")}
    # Made by an adult: that adult's household. Otherwise the first (migrated) household.
    assert rows["old1"] == "hA"
    assert rows["old2"] in ("hA", "hB")
    # Running it again changes nothing.
    with get_db() as conn:
        households.init_family_devices(conn)
        assert {r["id"]: r["household_id"] for r in conn.execute("SELECT id, household_id FROM family_devices")} == rows


def test_switch_issues_a_refresh_token(client):
    token, _ = make_app_device(client)
    for path, body in (("/api/auth/switch", {"user_id": "kA"}), ("/api/auth/switch-parent", {"pin": "2222"})):
        r = client.post(path, json=body, headers={HEADER: token})
        assert r.status_code == 200, r.text
        refresh = r.json()["refreshToken"]
        claims = auth.decode_refresh_token(refresh)
        assert claims and claims["household_id"] == "hA"
        access = auth.decode_access_token(r.json()["token"])
        # The same sign-in: one session id for both tokens, and the refresh works.
        assert claims["sid"] == access["sid"]
        client.cookies.clear()
        again = client.post("/auth/refresh", headers={"x-refresh-token": refresh})
        assert again.status_code == 200, again.text


def test_any_adult_can_stop_this_device_but_only_in_their_household(client):
    token, _ = make_app_device(client)
    h = {HEADER: token}
    # A child, or an adult of another household, can't remove it.
    assert client.delete("/api/auth/family-device", headers={**h, **bearer("kA", "hA")}).status_code == 403
    assert client.delete("/api/auth/family-device", headers={**h, **bearer("oB", "hB")}).status_code == 404
    assert client.get("/api/auth/profiles", headers=h).status_code == 200
    # A plain parent of the household can.
    assert client.delete("/api/auth/family-device", headers={**h, **bearer("pA", "hA")}).status_code == 200
    assert client.get("/api/auth/profiles", headers=h).status_code == 401
    # Without a device token there is nothing to remove.
    assert client.delete("/api/auth/family-device", headers=bearer("pA", "hA")).status_code == 404
