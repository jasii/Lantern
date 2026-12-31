"""Households: migration, roles and isolation.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import archives, auth, db, parental, routes_auth, routes_households, routes_streams, sharing
from backend.db import get_db, hash_secret


def add_user(conn, uid, name, role="kid", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin, require_approval, approval_since) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?, 0, NULL)",
        (uid, name, hash_secret("pw"), role, pin, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


@pytest.fixture()
def env(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    db.init_db()
    with get_db() as conn:
        # Start clean: no migrated household, then build two households and a server admin.
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        add_user(conn, "root", "root", "admin", server_admin=True)
        for hid, name, owner in (("hA", "A family", "oA"), ("hB", "B family", "oB")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, 'root', 0)", (hid, name))
            suffix = hid[1]
            add_user(conn, f"o{suffix}", f"owner{suffix}", "parent", hash_secret("1111"))
            add_user(conn, f"p{suffix}", f"parent{suffix}", "parent", hash_secret("2222"))
            add_user(conn, f"k{suffix}", f"kid{suffix}", "kid")
            conn.execute("UPDATE households SET owner_id = ? WHERE id = ?", (owner, hid))
            join(conn, hid, f"o{suffix}", "owner")
            join(conn, hid, f"p{suffix}", "parent")
            join(conn, hid, f"k{suffix}", "kid")
    app = FastAPI()
    for r in (routes_auth.router, routes_households.router, routes_streams.router):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def as_user(uid, name="x", household_id=None):
    token = auth.create_access_token(uid, name, "kid", household_id=household_id)
    return {"Authorization": f"Bearer {token}"}


# --- migration ------------------------------------------------------------------------------


def test_migration_builds_one_household(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "m.db")
    db.init_db()
    with get_db() as conn:
        # Today's data: two admins and two kids, with progress, from before households existed.
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        conn.execute("DELETE FROM app_settings WHERE key = 'households_migrated'")
        add_user(conn, "a1", "alex", "admin", pin=hash_secret("1"))
        add_user(conn, "a2", "mum", "admin")
        add_user(conn, "k1", "kid1")
        add_user(conn, "k2", "kid2")
        conn.execute("UPDATE users SET is_server_admin = 0")
        conn.execute("UPDATE users SET daily_limit_minutes = 30 WHERE id = 'k1'")
        conn.execute("INSERT OR REPLACE INTO card_approvals (card_slug, approved_by, approved_at) VALUES ('c1', 'a1', 1)")
    db.init_db()
    db.init_db()  # idempotent
    with get_db() as conn:
        hh = conn.execute("SELECT * FROM households").fetchall()
        assert len(hh) == 1 and hh[0]["name"] == "alex's family" and hh[0]["owner_id"] == "a1"
        roles = {r["user_id"]: r["role"] for r in conn.execute("SELECT user_id, role FROM household_members")}
        assert roles == {"a1": "owner", "a2": "parent", "k1": "kid", "k2": "kid"}
        admins = {r["id"] for r in conn.execute("SELECT id FROM users WHERE is_server_admin = 1")}
        assert admins == {"a1", "a2"}
        assert conn.execute("SELECT daily_limit_minutes FROM users WHERE id = 'k1'").fetchone()[0] == 30
        assert conn.execute("SELECT card_slug FROM household_approvals WHERE household_id = ?", (hh[0]["id"],)).fetchone()


def test_fresh_install_gets_a_household(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "f.db")
    db.init_db()
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM households").fetchone()[0] == 1
        assert conn.execute("SELECT role FROM household_members").fetchone()[0] == "owner"


def test_one_owner_and_one_household_per_child(env):
    with get_db() as conn:
        with pytest.raises(Exception):
            join(conn, "hA", "root", "owner")
    with get_db() as conn:
        with pytest.raises(Exception):
            join(conn, "hB", "kA", "kid")


# --- tokens and /me -------------------------------------------------------------------------


def test_token_without_claim_falls_back_to_first_household(env):
    r = env.get("/api/auth/me", headers=as_user("oA"))
    assert r.json()["household"] == {"id": "hA", "name": "A family", "role": "owner"}
    assert r.json()["user"]["role"] == "parent"
    assert r.json()["server_admin"] is False


def test_claim_picks_household_when_member_and_is_ignored_otherwise(env):
    with get_db() as conn:
        join(conn, "hB", "oA", "parent")
    assert env.get("/api/auth/me", headers=as_user("oA", household_id="hB")).json()["household"]["id"] == "hB"
    assert len(env.get("/api/auth/me", headers=as_user("oA")).json()["households"]) == 2
    # A claim for a household the user is not in falls back instead of granting access.
    assert env.get("/api/auth/me", headers=as_user("pA", household_id="hB")).json()["household"]["id"] == "hA"


def test_me_for_kid_and_server_admin(env):
    kid = env.get("/api/auth/me", headers=as_user("kA")).json()
    assert kid["user"]["role"] == "kid" and kid["household"]["role"] == "kid" and kid["households"] == []
    root = env.get("/api/auth/me", headers=as_user("root")).json()
    assert root["user"]["role"] == "admin" and root["server_admin"] is True and root["household"] is None


def test_login_puts_household_in_token(env):
    r = env.post("/api/auth/login", json={"username": "ownerB", "password": "pw"})
    assert r.status_code == 200 and r.json()["user"]["role"] == "parent"
    me = env.get("/api/auth/me", headers={"Authorization": f"Bearer {r.json()['token']}"}).json()
    assert me["household"]["id"] == "hB"


# --- roles ----------------------------------------------------------------------------------


def test_helpers_enforce_roles(env):
    assert env.get("/api/household", headers=as_user("oA")).status_code == 200
    assert env.get("/api/household", headers=as_user("pA")).status_code == 200
    assert env.get("/api/household", headers=as_user("kA")).status_code == 403
    assert env.get("/api/household", headers=as_user("root")).status_code == 403  # no household of their own
    assert env.get("/api/household/me", headers=as_user("kA")).json()["role"] == "kid"


def test_owner_adds_child_with_unusable_password_parent_cannot(env):
    r = env.post("/api/admin/users", json={"username": "newkid", "role": "kid", "password": "secret"}, headers=as_user("oA"))
    assert r.status_code == 200 and r.json()["household_id"] == "hA"
    with get_db() as conn:
        row = conn.execute("SELECT password_hash FROM users WHERE id = ?", (r.json()["id"],)).fetchone()
        assert row[0] == "!"
        assert conn.execute("SELECT role FROM household_members WHERE user_id = ?", (r.json()["id"],)).fetchone()[0] == "kid"
    # The unusable hash never matches, so the sign-in fails like any wrong password.
    assert env.post("/api/auth/login", json={"username": "newkid", "password": "secret"}).status_code == 401
    assert env.post("/api/admin/users", json={"username": "k2", "role": "kid"}, headers=as_user("pA")).status_code == 403
    assert env.post("/api/admin/users", json={"username": "adult", "role": "admin", "password": "x"}, headers=as_user("oA")).status_code == 403
    assert env.post("/api/admin/users", json={"username": "k3", "role": "kid"}, headers=as_user("kA")).status_code == 403


def test_parent_edits_children_only(env):
    ok = env.patch("/api/admin/users/kA", json={"daily_limit_minutes": 45, "require_approval": True}, headers=as_user("pA"))
    assert ok.status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT daily_limit_minutes, require_approval FROM users WHERE id = 'kA'").fetchone()[:] == (45, 1)
    assert env.patch("/api/admin/users/oA", json={"max_volume": 50}, headers=as_user("pA")).status_code == 403
    assert env.patch("/api/admin/users/kA", json={"role": "admin"}, headers=as_user("pA")).status_code == 403
    assert env.patch("/api/admin/users/kA", json={"password": "x"}, headers=as_user("pA")).status_code == 403
    assert env.patch("/api/admin/users/kA", json={"max_volume": 50}, headers=as_user("kA")).status_code == 403


def test_only_owner_removes_people(env):
    assert env.delete("/api/admin/users/kA", headers=as_user("pA")).status_code == 403
    assert env.delete("/api/admin/users/oA", headers=as_user("oA")).status_code == 400
    assert env.delete("/api/admin/users/pA", headers=as_user("oA")).status_code == 200
    with get_db() as conn:
        # The parent left the household but the account stays.
        assert conn.execute("SELECT 1 FROM users WHERE id = 'pA'").fetchone()
        assert not conn.execute("SELECT 1 FROM household_members WHERE user_id = 'pA'").fetchone()
    assert env.delete("/api/admin/users/kA", headers=as_user("oA")).status_code == 200
    with get_db() as conn:
        assert not conn.execute("SELECT 1 FROM users WHERE id = 'kA'").fetchone()


def test_server_admin_keeps_global_tools(env):
    r = env.get("/api/admin/users", headers=as_user("root"))
    assert {u["id"] for u in r.json()["users"]} == {"root", "oA", "pA", "kA", "oB", "pB", "kB"}
    made = env.post("/api/admin/users", json={"username": "newB", "role": "kid", "password": "Quiet-harbour", "household_id": "hB"}, headers=as_user("root"))
    assert made.status_code == 200 and made.json()["household_id"] == "hB"
    assert env.post("/api/admin/users", json={"username": "lost", "role": "kid", "password": "p"}, headers=as_user("root")).status_code == 400
    assert env.delete("/api/admin/users/oA", headers=as_user("root")).status_code == 400  # owns a household
    # Server admin only: library settings stay out of reach for household adults.
    assert env.get("/api/admin/logs", headers=as_user("oA")).status_code == 403


def test_server_admin_role_change_keeps_memberships_consistent(env):
    assert env.patch("/api/admin/users/pA", json={"role": "admin"}, headers=as_user("root")).status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT is_server_admin FROM users WHERE id = 'pA'").fetchone()[0] == 1
    assert env.patch("/api/admin/users/pA", json={"role": "kid"}, headers=as_user("root")).status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT is_server_admin FROM users WHERE id = 'pA'").fetchone()[0] == 0
        assert conn.execute("SELECT role FROM household_members WHERE user_id = 'pA'").fetchone()[0] == "kid"


# --- isolation ------------------------------------------------------------------------------


def test_household_a_cannot_see_or_change_household_b(env):
    for who in ("oA", "pA"):
        h = as_user(who)
        people = {u["id"] for u in env.get("/api/admin/users", headers=h).json()["users"]}
        assert people == {"oA", "pA", "kA"}
        assert {m["id"] for m in env.get("/api/household", headers=h).json()["members"]} == {"oA", "pA", "kA"}
        assert env.patch("/api/admin/users/kB", json={"daily_limit_minutes": 5}, headers=h).status_code == 404
        assert env.patch("/api/admin/users/pB", json={"max_volume": 20}, headers=h).status_code == 404
        assert env.delete("/api/admin/users/kB", headers=h).status_code == (404 if who == "oA" else 403)
    with get_db() as conn:
        assert conn.execute("SELECT daily_limit_minutes FROM users WHERE id = 'kB'").fetchone()[0] is None
        assert conn.execute("SELECT 1 FROM users WHERE id = 'kB'").fetchone()


def test_approval_counts_and_decisions_are_per_household(env, monkeypatch):
    monkeypatch.setattr(archives, "_scanned", None)
    monkeypatch.setattr(archives, "build_library", lambda: [{"slug": "book", "card": {"Title": "Book"}}])
    with get_db() as conn:
        conn.execute("UPDATE users SET require_approval = 1, approval_since = 100 WHERE id = 'kA'")
        conn.execute("INSERT OR REPLACE INTO card_first_seen (card_slug, first_seen) VALUES ('book', 200)")
        sharing.share_cards(conn, ["hA", "hB"], ["book"])
    a = env.get("/api/admin/approvals", headers=as_user("oA")).json()
    b = env.get("/api/admin/approvals", headers=as_user("oB")).json()
    assert a["kids"] == 1 and [c["slug"] for c in a["cards"]] == ["book"]
    assert b == {"kids": 0, "cards": []}
    # B approving does not approve for A, and A approving does not touch B.
    assert env.post("/api/admin/approvals/book", headers=as_user("oB")).status_code == 200
    assert [c["slug"] for c in env.get("/api/admin/approvals", headers=as_user("oA")).json()["cards"]] == ["book"]
    kid_a = {"id": "kA", "role": "kid"}
    card = {"slug": "book"}
    assert not parental.card_allowed(kid_a, card)
    assert env.post("/api/admin/approvals", headers=as_user("pA")).json()["approved"] == 1
    assert parental.card_allowed(kid_a, card)
    assert env.get("/api/admin/approvals", headers=as_user("kA")).status_code == 403
    assert env.get("/api/admin/approvals", headers=as_user("oA")).json()["cards"] == []


def test_child_in_other_household_is_not_approved_by_a(env):
    with get_db() as conn:
        conn.execute("UPDATE users SET require_approval = 1, approval_since = 100 WHERE id IN ('kA', 'kB')")
        conn.execute("INSERT OR REPLACE INTO card_first_seen (card_slug, first_seen) VALUES ('book', 200)")
        sharing.share_cards(conn, ["hA", "hB"], ["book"])
        conn.execute("INSERT INTO household_approvals (household_id, card_slug, approved_by, approved_at) VALUES ('hA', 'book', 'oA', 1)")
    assert parental.card_allowed({"id": "kA", "role": "kid"}, {"slug": "book"})
    assert not parental.card_allowed({"id": "kB", "role": "kid"}, {"slug": "book"})


def test_my_households_lists_only_mine(env):
    with get_db() as conn:
        join(conn, "hB", "oA", "parent")
    mine = env.get("/api/households", headers=as_user("oA")).json()
    assert {h["id"] for h in mine["households"]} == {"hA", "hB"}
    assert {h["id"] for h in env.get("/api/households", headers=as_user("pA")).json()["households"]} == {"hA"}


def test_activity_log_names_and_pictures_people(env):
    from backend.db import log_activity

    with get_db() as db:
        db.execute("UPDATE users SET avatar = 'Z' WHERE id = 'oA'")
        name = db.execute("SELECT username FROM users WHERE id = 'oA'").fetchone()["username"]
    log_activity("source_import", user_id="oA", client_name="Web")
    log_activity("login_failed", username="stranger")
    failed, imported = env.get("/api/admin/logs?limit=2", headers=as_user("root")).json()["logs"]
    # A job that logged only an id still gets its person's name and picture.
    assert (imported["username"], imported["avatar"], imported["user_exists"]) == (name, "Z", True)
    assert "avatarUrl" in imported
    assert failed["username"] == "stranger" and failed["user_exists"] is False and "avatar" not in failed
