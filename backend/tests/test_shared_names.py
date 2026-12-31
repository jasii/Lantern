"""Different families may use the same names: migration, uniqueness per family, sign-in, rate limits, admin views.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import sqlite3
import stat
import time

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import archives, auth, db, ratelimit, routes_abs, routes_analytics, routes_auth, routes_children
from backend import routes_households, routes_streams, sign_in
from backend.db import get_db, hash_secret

NAME_TAKEN = "Someone in this family already uses that name"
GENERIC_401 = "Invalid username or password"
ALPHA = "alpha-pass-1"  # Smith's Emma
BRAVO = "bravo-pass-1"  # Jones's Emma
WRONG = "guess-guess-1"
NEWPW = "Quiet-harbour-1"


def add_user(conn, uid, name, role="parent", secret="pw", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret(secret), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


def bearer(uid, hid=None):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'parent', household_id=hid)}"}


ROOT = lambda: bearer("root")  # noqa: E731
OWNER_A = lambda: bearer("oA", "hA")  # noqa: E731
OWNER_B = lambda: bearer("oB", "hB")  # noqa: E731
PARENT_A = lambda: bearer("pA", "hA")  # noqa: E731


@pytest.fixture()
def env(tmp_path, monkeypatch):
    """Smith (hA): Emma (owner), Pat (parent), Bo (child). Jones (hB): Emma (owner), Bo (child). A server admin with no family."""
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    monkeypatch.setattr(archives, "_scanned", None)
    monkeypatch.setattr(archives, "build_library", lambda: [])
    ratelimit._attempts.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        add_user(conn, "root", "root", "admin", "root-pass-1", server_admin=True)
        for hid, name in (("hA", "Smith"), ("hB", "Jones")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, 'root', 0)", (hid, name))
        add_user(conn, "oA", "Emma", "parent", ALPHA, pin="1111")
        add_user(conn, "pA", "Pat", "parent", "pat-pass-123", pin="2222")
        add_user(conn, "kA", "Bo", "kid")
        add_user(conn, "oB", "Emma", "parent", BRAVO, pin="3333")
        add_user(conn, "kB", "Bo", "kid")
        for hid, uid, role in (
            ("hA", "oA", "owner"), ("hA", "pA", "parent"), ("hA", "kA", "kid"), ("hB", "oB", "owner"), ("hB", "kB", "kid"),
        ):
            join(conn, hid, uid, role)
        conn.execute("UPDATE households SET owner_id = 'oA' WHERE id = 'hA'")
        conn.execute("UPDATE households SET owner_id = 'oB' WHERE id = 'hB'")
    app = FastAPI()
    for r in (
        routes_auth.router, routes_households.router, routes_streams.router, routes_analytics.router,
        routes_children.router, routes_abs.router,
    ):
        app.include_router(r)
    with TestClient(app) as c:
        yield c
    ratelimit._attempts.clear()


def set_secret(uid, secret):
    with get_db() as conn:
        conn.execute("UPDATE users SET password_hash = ? WHERE id = ?", (hash_secret(secret), uid))


def web_login(env, username, secret, **extra):
    return env.post("/api/auth/login", json={"username": username, "password": secret, **extra})


def abs_login(env, username, secret):
    return env.post("/login", json={"username": username, "password": secret})


# --- migration -------------------------------------------------------------------------------


def fk_tables(conn):
    """Every table with a foreign key to users."""
    out = []
    for t in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table'").fetchall():
        if any(fk["table"] == "users" for fk in conn.execute(f"PRAGMA foreign_key_list('{t['name']}')")):
            out.append(t["name"])
    return out


def make_old_database(path):
    """The schema before this change: `username TEXT UNIQUE`, plus a custom index and trigger on users."""
    conn = sqlite3.connect(path)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=OFF")
    create = conn.execute("SELECT sql FROM sqlite_master WHERE name = 'users'").fetchone()["sql"]
    assert "username TEXT NOT NULL" in create
    old = create.replace("username TEXT NOT NULL", "username TEXT UNIQUE NOT NULL", 1).replace("users", "users_old", 1)
    conn.execute(old)
    conn.execute("INSERT INTO users_old SELECT * FROM users")
    conn.execute("DROP TABLE users")
    conn.execute("ALTER TABLE users_old RENAME TO users")
    conn.execute("DROP INDEX IF EXISTS idx_users_username")
    conn.execute("CREATE INDEX idx_users_role_custom ON users(role)")
    conn.execute("CREATE TRIGGER trg_users_custom AFTER INSERT ON users BEGIN SELECT 1; END")
    conn.commit()
    conn.close()


def test_migration_keeps_every_row_and_runs_once(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    path = tmp_path / "old.db"
    monkeypatch.setattr(db, "DB_PATH", path)
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        add_user(conn, "zz", "Zed", "parent", pin="1234")
        add_user(conn, "aa", "Amy", "parent")
        add_user(conn, "mm", "Max", "kid")
        conn.execute("UPDATE users SET daily_limit_minutes = 45, abs_password_hash = 'h', avatar = 'fox' WHERE id = 'mm'")
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('h1', 'Fam', 'zz', 0)")
        join(conn, "h1", "zz", "owner")
        join(conn, "h1", "mm", "kid")
        conn.execute("INSERT INTO api_tokens (id, user_id, name, token_hash, created_at) VALUES ('t1', 'zz', 'n', 'x', 0)")
        conn.execute("INSERT INTO webauthn_credentials (id, user_id, credential_id, public_key, created_at) VALUES ('w1', 'zz', 'c', 'k', 0)")
        conn.execute("INSERT INTO playback_progress (user_id, card_slug, updated_at) VALUES ('mm', 'a', 0)")
        conn.execute("INSERT INTO listening_stats (user_id, card_slug) VALUES ('mm', 'a')")
        conn.execute("INSERT INTO user_prefs (user_id, key, value) VALUES ('mm', 'k', 'v')")
        conn.execute("INSERT INTO up_next (user_id, card_slug, added_at) VALUES ('mm', 'a', 0)")
    make_old_database(path)

    check = sqlite3.connect(path)
    check.row_factory = sqlite3.Row
    tables = fk_tables(check)
    assert {"api_tokens", "webauthn_credentials", "household_members", "playback_progress", "listening_stats"} <= set(tables)
    before = {t: check.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] for t in tables}
    users_before = [tuple(r) for r in check.execute("SELECT rowid, * FROM users ORDER BY rowid")]
    assert any(i["unique"] and i["origin"] == "u" for i in check.execute("PRAGMA index_list(users)"))
    check.close()
    assert before["household_members"] == 2 and before["api_tokens"] == 1

    db.init_db()

    check = sqlite3.connect(path)
    check.row_factory = sqlite3.Row
    assert {t: check.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] for t in tables} == before
    assert [tuple(r) for r in check.execute("SELECT rowid, * FROM users ORDER BY rowid")] == users_before
    assert check.execute("PRAGMA foreign_key_check").fetchall() == []
    assert not any(i["unique"] and i["origin"] == "u" for i in check.execute("PRAGMA index_list(users)"))
    names = {r["name"] for r in check.execute("SELECT name FROM sqlite_master WHERE tbl_name = 'users'")}
    assert {"idx_users_username", "idx_users_role_custom", "trg_users_custom"} <= names
    check.close()
    # Same name twice is now fine for the table itself, and foreign keys are back on.
    with get_db() as conn:
        add_user(conn, "dup1", "Twin")
        add_user(conn, "dup2", "Twin")
        assert conn.execute("PRAGMA foreign_keys").fetchone()[0] == 1
    # The backup is next to the database, private, and a copy from before the rebuild.
    backup = tmp_path / "old.db.before-shared-names.bak"
    assert backup.exists() and stat.S_IMODE(backup.stat().st_mode) == 0o600
    bk = sqlite3.connect(backup)
    assert bk.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 3
    assert any(i[2] and i[3] == "u" for i in bk.execute("PRAGMA index_list(users)"))
    bk.close()
    # Starting again does nothing: no second backup, rows untouched.
    db.init_db()
    assert sorted(p.name for p in tmp_path.glob("old.db.before-shared-names*")) == ["old.db.before-shared-names.bak"]
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM api_tokens").fetchone()[0] == 1


def test_migration_never_overwrites_an_existing_backup(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    path = tmp_path / "old.db"
    monkeypatch.setattr(db, "DB_PATH", path)
    db.init_db()
    make_old_database(path)
    existing = tmp_path / "old.db.before-shared-names.bak"
    existing.write_bytes(b"precious")
    db.init_db()
    assert existing.read_bytes() == b"precious"
    assert (tmp_path / "old.db.before-shared-names.1.bak").exists()


def test_fresh_database_has_no_unique_username(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "fresh.db")
    db.init_db()
    with get_db() as conn:
        assert not db._users_username_is_unique(conn)
        assert conn.execute("SELECT 1 FROM sqlite_master WHERE name = 'idx_users_username'").fetchone()
    assert not list(tmp_path.glob("*.bak"))


# --- uniqueness per family -------------------------------------------------------------------


def create_user(env, headers, **body):
    return env.post("/api/admin/users", headers=headers, json=body)


def test_same_names_in_two_families_are_fine(env):
    assert create_user(env, ROOT(), username="Zed", role="kid", household_id="hA").status_code == 200
    assert create_user(env, ROOT(), username="zed", role="kid", household_id="hB").status_code == 200
    # The owner adds a child with a name only another family uses.
    assert create_user(env, OWNER_B(), username="Pat", role="kid").status_code == 200


def test_same_family_still_conflicts_ignoring_case(env):
    for headers, name in ((OWNER_A(), "bo"), (OWNER_A(), "EMMA"), (OWNER_A(), "pat"), (ROOT(), "BO")):
        r = create_user(env, headers, username=name, role="kid", household_id="hA")
        assert r.status_code == 409 and r.json()["detail"] == NAME_TAKEN, (name, r.text)


def test_accounts_without_a_family_are_unique_among_themselves(env):
    assert create_user(env, ROOT(), username="Admin2", password=NEWPW, role="admin").status_code == 200
    r = create_user(env, ROOT(), username="admin2", password=NEWPW, role="admin")
    assert r.status_code == 409 and r.json()["detail"] == NAME_TAKEN
    assert create_user(env, ROOT(), username="ROOT", password=NEWPW, role="admin").status_code == 409
    # A name used inside a family is no obstacle outside of it.
    assert create_user(env, ROOT(), username="Emma", password=NEWPW, role="admin").status_code == 200


def test_admin_creates_a_family_with_a_name_used_elsewhere(env):
    r = env.post(
        "/api/admin/households",
        headers=ROOT(),
        json={"name": "C", "owner": {"username": "emma", "password": NEWPW, "pin": "1234"}},
    )
    assert r.status_code == 200, r.text


def test_renaming_checks_the_family_only(env):
    # Pat (Smith) may take a name only Jones uses, but not one Smith has.
    assert env.patch("/api/auth/me", headers=PARENT_A(), json={"username": "emma"}).json()["detail"] == NAME_TAKEN
    assert env.patch("/api/auth/me", headers=PARENT_A(), json={"username": "BO"}).status_code == 409
    with get_db() as conn:
        add_user(conn, "xB", "Quinn")
        join(conn, "hB", "xB", "parent")
    assert env.patch("/api/auth/me", headers=PARENT_A(), json={"username": "quinn"}).status_code == 200
    # Changing only the case of your own name is fine.
    assert env.patch("/api/auth/me", headers=PARENT_A(), json={"username": "QUINN"}).status_code == 200


def test_renaming_an_adult_in_two_families_checks_both(env):
    with get_db() as conn:
        join(conn, "hB", "pA", "parent")
        add_user(conn, "xB", "Quinn")
        join(conn, "hB", "xB", "parent")
    # Pat is in Smith and Jones now; Jones already has a Quinn.
    r = env.patch("/api/auth/me", headers=bearer("pA", "hA"), json={"username": "quinn"})
    assert r.status_code == 409 and r.json()["detail"] == NAME_TAKEN
    assert env.patch("/api/auth/me", headers=bearer("pA", "hA"), json={"username": "Pia"}).status_code == 200


def test_admin_renames_a_child(env):
    assert env.patch("/api/admin/users/kA", headers=OWNER_A(), json={"username": "pat"}).json()["detail"] == NAME_TAKEN
    assert env.patch("/api/admin/users/kA", headers=OWNER_A(), json={"username": "BO"}).status_code == 200
    assert env.patch("/api/admin/users/kA", headers=ROOT(), json={"username": "Emma"}).status_code == 409
    with get_db() as conn:
        add_user(conn, "xB", "Quinn")
        join(conn, "hB", "xB", "parent")
    assert env.patch("/api/admin/users/kA", headers=OWNER_A(), json={"username": "Quinn"}).status_code == 200


def make_parent_invite(env, headers):
    r = env.post("/api/household/invites", headers=headers)
    assert r.status_code == 200, r.text
    return r.json()["token"]


def test_invite_with_a_new_account_that_clashes(env):
    token = make_parent_invite(env, OWNER_A())
    body = {"username": "pat", "password": NEWPW, "pin": "1234"}
    r = env.post(f"/api/invites/{token}/accept", json=body)
    assert r.status_code == 409 and r.json()["detail"] == NAME_TAKEN
    # The link was not used up.
    ok = env.post(f"/api/invites/{token}/accept", json={**body, "username": "Quinn"})
    assert ok.status_code == 200, ok.text


def test_invite_with_a_new_account_using_another_familys_name(env):
    token = make_parent_invite(env, OWNER_B())
    # "Pat" exists in Smith only: fine for Jones.
    r = env.post(f"/api/invites/{token}/accept", json={"username": "Pat", "password": NEWPW, "pin": "1234"})
    assert r.status_code == 200, r.text


def test_invite_accepted_while_signed_in_into_a_family_with_that_name(env):
    token = make_parent_invite(env, OWNER_A())
    # Jones's Emma joins Smith, which already has an Emma.
    r = env.post(f"/api/invites/{token}/accept", headers=OWNER_B(), json={})
    assert r.status_code == 409 and r.json()["detail"] == NAME_TAKEN
    with get_db() as conn:
        assert conn.execute("SELECT 1 FROM household_members WHERE household_id = 'hA' AND user_id = 'oB'").fetchone() is None
        add_user(conn, "xB", "Quinn", "parent", pin="4444")
        join(conn, "hB", "xB", "parent")
    # Not used up: someone without a clash can still use it.
    ok = env.post(f"/api/invites/{token}/accept", headers=bearer("xB", "hB"), json={})
    assert ok.status_code == 200, ok.text


def test_new_family_invite_accepts_any_name(env):
    r = env.post("/api/admin/household-invites", headers=ROOT())
    assert r.status_code == 200, r.text
    ok = env.post(
        f"/api/invites/{r.json()['token']}/accept",
        json={"household_name": "C", "username": "Emma", "password": NEWPW, "pin": "1234"},
    )
    assert ok.status_code == 200, ok.text


def test_409_never_mentions_other_families(env):
    r = create_user(env, OWNER_A(), username="Emma", role="kid")
    assert r.status_code == 409
    assert "Jones" not in r.text and "Smith" not in r.text


# --- sign-in -------------------------------------------------------------------------------


def test_sign_in_picks_the_account_by_password(env):
    a = web_login(env, "Emma", ALPHA)
    b = web_login(env, "Emma", BRAVO)
    assert a.status_code == 200 and a.json()["user"]["id"] == "oA"
    assert b.status_code == 200 and b.json()["user"]["id"] == "oB"
    bad = web_login(env, "Emma", WRONG)
    assert bad.status_code == 401 and bad.json()["detail"] == GENERIC_401


def test_both_accounts_match_asks_for_the_family(env):
    set_secret("oB", ALPHA)
    r = web_login(env, "Emma", ALPHA)
    assert r.status_code == 409
    assert r.json()["detail"] == {"code": "family_required", "message": "Enter your family name too."}
    # The family field picks one, ignoring case and spaces.
    assert web_login(env, "Emma", ALPHA, family="Jones").json()["user"]["id"] == "oB"
    assert web_login(env, "Emma", ALPHA, family="  smith ").json()["user"]["id"] == "oA"
    # Or "Name@Family" in the name box.
    assert web_login(env, "Emma@Smith", ALPHA).json()["user"]["id"] == "oA"
    assert web_login(env, "Emma@JONES", ALPHA).json()["user"]["id"] == "oB"
    # A name that has an "@" of its own still works.
    with get_db() as conn:
        add_user(conn, "at", "a@b", "parent", "at-pass-1234")
    assert web_login(env, "a@b", "at-pass-1234").json()["user"]["id"] == "at"


def test_wrong_family_is_the_generic_401(env):
    good = web_login(env, "Emma", WRONG).json()
    for r in (
        web_login(env, "Emma@Nowhere", ALPHA),
        web_login(env, "Emma", ALPHA, family="Nowhere"),
        web_login(env, "Emma", ALPHA, family="Jones"),  # Jones has an Emma, but with another password
    ):
        assert r.status_code == 401 and r.json() == good


def test_two_families_with_the_same_name_cannot_be_told_apart(env):
    with get_db() as conn:
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('hC', 'Smith', 'root', 0)")
        add_user(conn, "oC", "Emma", "parent", ALPHA, pin="5555")
        join(conn, "hC", "oC", "owner")
    r = web_login(env, "Emma", ALPHA, family="Smith")
    assert r.status_code == 409
    assert r.json()["detail"] == {"code": "family_ambiguous", "message": "Ask your server admin for help signing in."}
    r = web_login(env, "Emma@Smith", ALPHA)
    assert r.json()["detail"]["code"] == "family_ambiguous"


def test_server_admin_without_a_family_signs_in(env):
    r = web_login(env, "root", "root-pass-1")
    assert r.status_code == 200 and r.json()["user"]["role"] == "admin"
    assert web_login(env, "root", "root-pass-1", family="Smith").status_code == 401


def test_children_never_sign_in_with_a_password(env):
    r = web_login(env, "Bo", "pw")
    assert r.status_code == 403 and r.json()["detail"] == "Children sign in from the profile screen."
    # An adult with the same name wins over the children.
    with get_db() as conn:
        add_user(conn, "ak", "Mia", "parent", "mia-pass-123")
        join(conn, "hA", "ak", "parent")
        add_user(conn, "kk", "Mia", "kid", "mia-pass-123")
        join(conn, "hB", "kk", "kid")
    r = web_login(env, "Mia", "mia-pass-123")
    assert r.status_code == 200 and r.json()["user"]["id"] == "ak"


def test_inactive_accounts_do_not_count(env):
    set_secret("oB", ALPHA)
    with get_db() as conn:
        conn.execute("UPDATE users SET is_active = 0 WHERE id = 'oB'")
    assert web_login(env, "Emma", ALPHA).json()["user"]["id"] == "oA"


def test_abs_sign_in_for_adults(env):
    a = abs_login(env, "Emma", ALPHA)
    assert a.status_code == 200 and a.json()["user"]["id"] == "oA"
    assert abs_login(env, "Emma", BRAVO).json()["user"]["id"] == "oB"
    set_secret("oB", ALPHA)
    both = abs_login(env, "Emma", ALPHA)
    assert both.status_code == 401 and both.json()["detail"] == "Sign in as Name@Family"
    assert abs_login(env, "Emma@Jones", ALPHA).json()["user"]["id"] == "oB"
    assert abs_login(env, "Emma@smith", ALPHA).json()["user"]["id"] == "oA"
    wrong = abs_login(env, "Emma@Nowhere", ALPHA)
    assert wrong.status_code == 401 and wrong.json()["detail"] == GENERIC_401


def test_abs_sign_in_for_children_uses_the_app_password(env):
    with get_db() as conn:
        conn.execute("UPDATE users SET abs_password_hash = ? WHERE id = 'kA'", (hash_secret("storytime-a1"),))
        conn.execute("UPDATE users SET abs_password_hash = ? WHERE id = 'kB'", (hash_secret("storytime-b1"),))
    assert abs_login(env, "Bo", "storytime-a1").json()["user"]["id"] == "kA"
    assert abs_login(env, "Bo", "storytime-b1").json()["user"]["id"] == "kB"
    assert abs_login(env, "Bo", "pw").status_code == 401
    with get_db() as conn:
        conn.execute("UPDATE users SET abs_password_hash = ? WHERE id = 'kB'", (hash_secret("storytime-a1"),))
    both = abs_login(env, "Bo", "storytime-a1")
    assert both.status_code == 401 and both.json()["detail"] == "Sign in as Name@Family"
    assert abs_login(env, "Bo@Jones", "storytime-a1").json()["user"]["id"] == "kB"
    assert abs_login(env, "Bo@smith", "storytime-a1").json()["user"]["id"] == "kA"


def test_abs_sign_in_with_spaces_in_the_family_name(env):
    with get_db() as conn:
        conn.execute("UPDATE households SET name = 'The Smith Family' WHERE id = 'hA'")
        conn.execute("UPDATE users SET abs_password_hash = ? WHERE id IN ('kA', 'kB')", (hash_secret("storytime-a1"),))
    for typed in ("Bo@The Smith Family", "bo@the smith family", " Bo @ The Smith Family "):
        assert abs_login(env, typed, "storytime-a1").json()["user"]["id"] == "kA"
    assert abs_login(env, "Bo@TheSmithFamily", "storytime-a1").status_code == 401


# --- rate limits ----------------------------------------------------------------------------


def test_a_second_account_with_the_name_cannot_clear_the_counters(env):
    # Someone with their own Emma (Jones) guesses Smith's Emma, signing in to their own to wipe the failures.
    for _ in range(3):
        assert web_login(env, "Emma@Smith", WRONG).status_code == 401
    assert web_login(env, "Emma@Jones", BRAVO).status_code == 200
    for _ in range(2):
        assert web_login(env, "Emma@Smith", WRONG).status_code == 401
    # Five wrong guesses, and the success did not give them back.
    assert web_login(env, "Emma@Smith", WRONG).status_code == 429
    assert web_login(env, "Emma@Jones", BRAVO).status_code == 429


def test_changing_the_family_gives_no_new_tries(env):
    for i in range(5):
        assert web_login(env, f"Emma@Fam{i}", WRONG).status_code == 401
    assert web_login(env, "Emma@Smith", ALPHA).status_code == 429
    assert web_login(env, "Emma", ALPHA, family="Smith").status_code == 429


def test_family_field_gives_no_new_tries_either(env):
    for i in range(5):
        assert web_login(env, "Emma", WRONG, family=f"Fam{i}").status_code == 401
    assert web_login(env, "Emma", ALPHA, family="Smith").status_code == 429


def test_one_account_keeps_the_old_behaviour(env):
    # Pat is the only Pat: a success still clears the failed guesses.
    for _ in range(3):
        assert web_login(env, "Pat", WRONG).status_code == 401
    assert web_login(env, "Pat", "pat-pass-123").status_code == 200
    for _ in range(4):
        assert web_login(env, "Pat", WRONG).status_code == 401


def test_past_sign_in_does_not_lift_the_name_limit_when_the_name_is_shared(env, monkeypatch):
    monkeypatch.setattr(ratelimit, "_signed_in_before", lambda ip, name: True)
    now = time.time()
    ratelimit._attempts["login:emma"] = [now] * 30
    ratelimit._attempts["login:pat"] = [now] * 30
    with pytest.raises(Exception) as exc:
        ratelimit.LoginAttempt("9.9.9.9", "Emma")
    assert getattr(exc.value, "status_code", None) == 429
    ratelimit.LoginAttempt("9.9.9.9", "Pat")  # one account, signed in from here before: lifted as always


# --- isolation and admin views --------------------------------------------------------------


def test_one_familys_emma_cannot_reach_the_others(env):
    assert env.get("/api/household/children/kB/rules", headers=PARENT_A()).status_code == 404
    assert env.patch("/api/admin/users/oB", headers=OWNER_A(), json={"max_volume": 20}).status_code == 404
    assert env.delete("/api/admin/users/oB", headers=OWNER_A()).status_code == 404
    assert env.get("/api/admin/analytics", params={"user_id": "oB"}, headers=OWNER_A()).status_code == 404
    people = env.get("/api/admin/users", headers=OWNER_A()).json()["users"]
    assert sorted(p["id"] for p in people) == ["kA", "oA", "pA"]


def test_non_admin_responses_carry_no_family_names_of_others(env):
    for headers in (OWNER_A(), PARENT_A()):
        for path in ("/api/admin/users", "/api/admin/analytics", "/api/admin/digest", "/api/admin/history", "/api/stats"):
            r = env.get(path, headers=headers)
            assert r.status_code == 200, (path, r.text)
            assert "Jones" not in r.text, path
            assert '"families"' not in r.text, path
    assert "Jones" not in env.get("/api/household", headers=OWNER_A()).text
    assert "Smith" not in env.get("/api/household", headers=OWNER_B()).text


def test_server_admin_views_name_the_families(env):
    users = {u["id"]: u for u in env.get("/api/admin/users", headers=ROOT()).json()["users"]}
    assert users["oA"]["families"] == ["Smith"] and users["oB"]["families"] == ["Jones"]
    assert users["root"]["families"] == []
    assert users["kA"]["families"] == ["Smith"] and users["kB"]["families"] == ["Jones"]

    with get_db() as conn:
        conn.execute(
            "INSERT INTO active_streams (session_id, user_id, username, card_slug, card_title, track_num, track_title, started_at, last_heartbeat_at) "
            "VALUES ('s1', 'oB', 'Emma', 'a', 'A', 1, 'T', ?, ?)",
            (time.time(), time.time()),
        )
    streams = env.get("/api/admin/streams", headers=ROOT()).json()["streams"]
    assert streams and streams[0]["families"] == ["Jones"]

    with get_db() as conn:
        conn.execute("INSERT INTO activity_logs (timestamp, user_id, username, event_type) VALUES (?, 'oA', 'Emma', 'x')", (time.time(),))
    logs = env.get("/api/admin/logs", params={"event_type": "x"}, headers=ROOT()).json()["logs"]
    assert logs[0]["families"] == ["Smith"]
    by_id = env.get("/api/admin/logs", params={"user_id": "oB"}, headers=ROOT()).json()["logs"]
    assert all(entry["user_id"] == "oB" for entry in by_id)

    people = {p["id"]: p for p in env.get("/api/admin/analytics", headers=ROOT()).json()["people"]}
    assert people["oA"]["families"] == ["Smith"] and people["oB"]["families"] == ["Jones"]

    stats = env.get("/api/stats", params={"scope": "all"}, headers=ROOT()).json()["byUser"]
    assert {r["user_id"]: r["families"] for r in stats}["oB"] == ["Jones"]

    kids = {k["id"]: k for k in env.get("/api/admin/digest", headers=ROOT()).json()["kids"]}
    assert kids["kA"]["families"] == ["Smith"] and kids["kB"]["families"] == ["Jones"]


def test_failed_sign_ins_are_counted_per_account(env):
    for _ in range(2):
        assert web_login(env, "Emma@Smith", WRONG).status_code == 401
    users = {u["id"]: u for u in env.get("/api/admin/users", headers=ROOT()).json()["users"]}
    assert users["oA"]["failedLogins7d"] == 2 and users["oB"]["failedLogins7d"] == 0


# --- capital letters -------------------------------------------------------------------------


@pytest.mark.parametrize("typed", ["Pat", "pat", "PAT", " pAt ", "pat@smith", "PAT@SMITH"])
def test_sign_in_ignores_capital_letters(env, typed):
    r = web_login(env, typed, "pat-pass-123")
    assert r.status_code == 200, r.text
    assert (r.json()["user"]["id"], r.json()["user"]["username"]) == ("pA", "Pat")
    assert abs_login(env, typed, "pat-pass-123").status_code == 200
    # The password still minds them.
    assert web_login(env, typed, "PAT-PASS-123").status_code == 401


def test_sign_in_with_the_family_field_ignores_capital_letters(env):
    set_secret("oB", ALPHA)
    assert web_login(env, "emma", ALPHA).status_code == 409
    assert web_login(env, "emma", ALPHA, family="jones").json()["user"]["id"] == "oB"


def test_names_that_differ_only_in_capital_letters(env):
    """Two families, "Emma" and "emma". The password decides; with the same password the spelling does, then the family."""
    with get_db() as conn:
        conn.execute("UPDATE users SET username = 'emma' WHERE id = 'oB'")
    for typed in ("Emma", "emma", "EMMA"):
        assert web_login(env, typed, ALPHA).json()["user"]["id"] == "oA"
        assert web_login(env, typed, BRAVO).json()["user"]["id"] == "oB"
    set_secret("oB", ALPHA)
    assert web_login(env, "Emma", ALPHA).json()["user"]["id"] == "oA"
    assert web_login(env, "emma", ALPHA).json()["user"]["id"] == "oB"
    assert web_login(env, "EMMA", ALPHA).status_code == 409
    assert abs_login(env, "emma", ALPHA).status_code == 200
    assert abs_login(env, "EMMA", ALPHA).status_code == 401


def test_an_adult_wins_over_a_child_spelled_as_typed(env):
    with get_db() as conn:
        add_user(conn, "kC", "pat", "kid", "pat-pass-123")
        join(conn, "hB", "kC", "kid")
    assert web_login(env, "pat", "pat-pass-123").json()["user"]["id"] == "pA"


def test_an_exact_name_is_never_pushed_out_by_other_spellings(env):
    with get_db() as conn:
        for i in range(25):
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, 'ZOE', '', 'parent', 1, 0, 0)",
                (f"z{i}",),
            )
        add_user(conn, "zoe", "Zoe")
        found = sign_in.find_candidates(conn, "Zoe")
    assert len(found) == sign_in.MAX_CANDIDATES and found[0].user["id"] == "zoe"


def test_capital_letters_give_no_fresh_tries(env):
    codes = [web_login(env, name, WRONG).status_code for name in ("Pat", "pat", "PAT", "pAT", "paT", "PaT")]
    assert codes == [401] * 5 + [429]


def test_a_known_address_is_known_in_any_spelling(env):
    assert web_login(env, "pat", "pat-pass-123").status_code == 200
    ip = "testclient"
    assert all(ratelimit._signed_in_before(ip, name) for name in ("Pat", "pat", "PAT"))
