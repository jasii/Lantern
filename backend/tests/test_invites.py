"""Invites, multi-household sign-in, household switching and account rename/PIN.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import time

import pytest

from backend import ratelimit, sharing
from backend.db import get_db, verify_secret
from backend.tests.test_households import add_user, as_user, env, join  # noqa: F401 (env is a fixture)

ROOT = lambda: as_user("root")  # noqa: E731
OWNER_A = lambda: as_user("oA", household_id="hA")  # noqa: E731
PARENT_A = lambda: as_user("pA", household_id="hA")  # noqa: E731
OWNER_B = lambda: as_user("oB", household_id="hB")  # noqa: E731
KID_A = lambda: as_user("kA", household_id="hA")  # noqa: E731


@pytest.fixture(autouse=True)
def fresh_limits():
    ratelimit._attempts.clear()
    yield
    ratelimit._attempts.clear()


def make_invite(env, headers, path):  # noqa: F811
    r = env.post(path, headers=headers)
    assert r.status_code == 200, r.text
    return r.json()


def parent_invite(env, headers=None):  # noqa: F811
    return make_invite(env, headers or OWNER_A(), "/api/household/invites")


def start_invite(env):  # noqa: F811
    return make_invite(env, ROOT(), "/api/admin/household-invites")


def members(hid):
    with get_db() as db:
        return {r["user_id"]: r["role"] for r in db.execute("SELECT user_id, role FROM household_members WHERE household_id = ?", (hid,))}


# --- server admin: households ------------------------------------------------------------------


def test_admin_creates_household_with_owner(env):
    r = env.post(
        "/api/admin/households",
        headers=ROOT(),
        json={"name": "C family", "owner": {"username": "ownerC", "password": "Quiet-harbour", "pin": "1234"}},
    )
    assert r.status_code == 200, r.text
    hid = r.json()["id"]
    assert r.json()["ownerUsername"] == "ownerC"
    assert list(members(hid).values()) == ["owner"]
    login = env.post("/api/auth/login", json={"username": "ownerC", "password": "Quiet-harbour"})
    assert login.status_code == 200
    with get_db() as db:
        pin = db.execute("SELECT parent_pin_hash FROM users WHERE username = 'ownerC'").fetchone()[0]
    assert verify_secret("1234", pin)


def test_new_households_get_every_card_and_new_ones(env):
    with get_db() as db:
        db.execute("INSERT INTO card_first_seen (card_slug, first_seen) VALUES ('a', 1), ('b', 1)")
    made = env.post(
        "/api/admin/households",
        headers=ROOT(),
        json={"name": "C family", "owner": {"username": "ownerC", "password": "Quiet-harbour", "pin": "1234"}},
    )
    assert made.status_code == 200, made.text
    token = start_invite(env)["token"]
    invited = env.post(
        f"/api/invites/{token}/accept",
        json={"household_name": "D family", "username": "ownerD", "password": "Quiet-harbour", "pin": "1234"},
    )
    assert invited.status_code == 200, invited.text
    with get_db() as db:
        new = (made.json()["id"], invited.json()["household"]["id"])
        for hid in new:
            assert sharing.shared_card_slugs(db, hid) == ["a", "b"]
        sharing.auto_share(db, ["c"])
        for hid in new:
            assert sharing.shared_card_slugs(db, hid) == ["a", "b", "c"]
        assert sharing.shared_card_slugs(db, "hA") == []


def test_admin_create_household_validates(env):
    def create(owner, name="C"):
        return env.post("/api/admin/households", headers=ROOT(), json={"name": name, "owner": owner}).status_code

    # A new family has no one in it yet, so a name another family uses is fine (see test_shared_names.py).
    assert create({"username": "OWNERA", "password": "Quiet-harbour", "pin": "1234"}) == 200
    assert create({"username": "x1", "password": "short", "pin": "1234"}) == 400
    assert create({"username": "x1", "password": "Quiet-harbour", "pin": "12"}) == 400
    assert create({"username": "x1", "password": "Quiet-harbour", "pin": "1234"}, name=" ") == 400


def test_admin_household_routes_are_server_admin_only(env):
    body = {"name": "n", "owner": {"username": "zz1", "password": "Quiet-harbour", "pin": "1234"}}
    for who in (OWNER_A(), PARENT_A(), KID_A()):
        assert env.get("/api/admin/households", headers=who).status_code == 403
        assert env.post("/api/admin/households", headers=who, json=body).status_code == 403
        assert env.patch("/api/admin/households/hA", headers=who, json={"name": "x"}).status_code == 403
        assert env.post("/api/admin/households/hA/owner", headers=who, json={"user_id": "pA"}).status_code == 403
        assert env.request("DELETE", "/api/admin/households/hA", headers=who, json={"confirm": True}).status_code == 403
        assert env.post("/api/admin/household-invites", headers=who).status_code == 403
        assert env.get("/api/admin/household-invites", headers=who).status_code == 403
        assert env.delete("/api/admin/household-invites/x", headers=who).status_code == 403
    assert env.get("/api/admin/households").status_code == 401


def test_admin_lists_renames_and_changes_owner(env):
    listing = env.get("/api/admin/households", headers=ROOT()).json()["households"]
    assert {h["id"] for h in listing} == {"hA", "hB"}
    a = next(h for h in listing if h["id"] == "hA")
    assert (a["ownerUsername"], a["adults"], a["children"]) == ("ownerA", 2, 1)

    assert env.patch("/api/admin/households/hA", headers=ROOT(), json={"name": "Renamed"}).json()["name"] == "Renamed"
    assert env.patch("/api/admin/households/nope", headers=ROOT(), json={"name": "x"}).status_code == 404

    # Owner must be an adult member of that household.
    assert env.post("/api/admin/households/hA/owner", headers=ROOT(), json={"user_id": "kA"}).status_code == 400
    assert env.post("/api/admin/households/hA/owner", headers=ROOT(), json={"user_id": "pB"}).status_code == 404
    assert env.post("/api/admin/households/hA/owner", headers=ROOT(), json={"user_id": "oA"}).status_code == 400
    r = env.post("/api/admin/households/hA/owner", headers=ROOT(), json={"user_id": "pA"})
    assert r.status_code == 200 and r.json()["ownerId"] == "pA"
    assert members("hA")["pA"] == "owner" and members("hA")["oA"] == "parent"


def test_admin_delete_needs_confirm_and_removes_kids_only(env):
    assert env.request("DELETE", "/api/admin/households/hA", headers=ROOT(), json={"confirm": False}).status_code == 400
    assert env.request("DELETE", "/api/admin/households/nope", headers=ROOT(), json={"confirm": True}).status_code == 404
    with get_db() as db:
        db.execute("INSERT INTO activity_logs (event_type, user_id, username, timestamp) VALUES ('play', 'kA', 'kidA', 1)")
    r = env.request("DELETE", "/api/admin/households/hA", headers=ROOT(), json={"confirm": True})
    assert r.status_code == 200 and r.json()["childrenDeleted"] == 1
    with get_db() as db:
        ids = {x["id"] for x in db.execute("SELECT id FROM users")}
        assert "kA" not in ids and {"oA", "pA", "kB"} <= ids
        assert db.execute("SELECT 1 FROM activity_logs WHERE user_id = 'kA'").fetchone() is None
        assert db.execute("SELECT 1 FROM households WHERE id = 'hA'").fetchone() is None
        assert db.execute("SELECT 1 FROM households WHERE id = 'hB'").fetchone() is not None
    assert members("hB") == {"oB": "owner", "pB": "parent", "kB": "kid"}


def test_admin_new_household_invites_list_and_revoke(env):
    inv = start_invite(env)
    listed = env.get("/api/admin/household-invites", headers=ROOT()).json()["invites"]
    assert [i["id"] for i in listed] == [inv["id"]] and "token" not in listed[0]
    # An owner's invite is not a server invite.
    mine = parent_invite(env)
    assert env.delete(f"/api/admin/household-invites/{mine['id']}", headers=ROOT()).status_code == 404
    assert env.delete(f"/api/admin/household-invites/{inv['id']}", headers=ROOT()).status_code == 200
    assert env.get(f"/api/invites/{inv['token']}").status_code == 404


# --- owner ------------------------------------------------------------------------------------


def test_only_owner_can_use_owner_routes(env):
    inv = parent_invite(env)
    for who in (PARENT_A(), KID_A()):
        assert env.post("/api/household/invites", headers=who).status_code == 403
        assert env.get("/api/household/invites", headers=who).status_code == 403
        assert env.delete(f"/api/household/invites/{inv['id']}", headers=who).status_code == 403
        assert env.delete("/api/household/parents/pA", headers=who).status_code == 403
        assert env.post("/api/household/owner", headers=who, json={"user_id": "pA"}).status_code == 403
        assert env.patch("/api/household", headers=who, json={"name": "x"}).status_code == 403
    assert env.post("/api/household/invites").status_code == 401


def test_owner_invites_are_isolated_between_households(env):
    inv = parent_invite(env)
    assert [i["id"] for i in env.get("/api/household/invites", headers=OWNER_A()).json()["invites"]] == [inv["id"]]
    assert env.get("/api/household/invites", headers=OWNER_B()).json()["invites"] == []
    assert env.delete(f"/api/household/invites/{inv['id']}", headers=OWNER_B()).status_code == 404
    assert env.get(f"/api/invites/{inv['token']}").json()["valid"] is True
    assert env.delete(f"/api/household/invites/{inv['id']}", headers=OWNER_A()).status_code == 200
    assert env.get(f"/api/invites/{inv['token']}").status_code == 404


def test_owner_removes_parents_only_from_own_household(env):
    assert env.delete("/api/household/parents/pB", headers=OWNER_A()).status_code == 404
    assert env.delete("/api/household/parents/kA", headers=OWNER_A()).status_code == 404
    assert env.delete("/api/household/parents/oA", headers=OWNER_A()).status_code == 400
    assert env.delete("/api/household/parents/pA", headers=OWNER_A()).status_code == 200
    assert "pA" not in members("hA")
    with get_db() as db:
        assert db.execute("SELECT 1 FROM users WHERE id = 'pA'").fetchone() is not None
    assert members("hB")["pB"] == "parent"


def test_owner_hands_over_and_renames(env):
    assert env.post("/api/household/owner", headers=OWNER_A(), json={"user_id": "kA"}).status_code == 400
    assert env.post("/api/household/owner", headers=OWNER_A(), json={"user_id": "pB"}).status_code == 404
    assert env.post("/api/household/owner", headers=OWNER_A(), json={"user_id": "pA"}).status_code == 200
    assert members("hA")["pA"] == "owner" and members("hA")["oA"] == "parent"
    # The old owner is now a parent and loses owner routes.
    assert env.post("/api/household/invites", headers=OWNER_A()).status_code == 403
    assert env.patch("/api/household", headers=PARENT_A(), json={"name": "Our place"}).status_code == 200
    assert env.patch("/api/household", headers=PARENT_A(), json={"name": " "}).status_code == 400
    with get_db() as db:
        assert db.execute("SELECT name FROM households WHERE id = 'hA'").fetchone()[0] == "Our place"
        assert db.execute("SELECT name FROM households WHERE id = 'hB'").fetchone()[0] == "B family"


# --- public invite view -----------------------------------------------------------------------


def test_invite_view_shows_kind_name_and_state(env):
    inv = parent_invite(env)
    view = env.get(f"/api/invites/{inv['token']}").json()
    assert view == {"kind": "join_parent", "householdName": "A family", "valid": True, "status": "valid"}
    new = env.get(f"/api/invites/{start_invite(env)['token']}").json()
    assert new["kind"] == "new_household" and new["householdName"] is None and new["valid"] is True
    assert env.get("/api/invites/not-a-real-token").status_code == 404


def test_tokens_are_stored_hashed_and_expire_in_seven_days(env):
    inv = parent_invite(env)
    with get_db() as db:
        row = db.execute("SELECT * FROM household_invites WHERE id = ?", (inv["id"],)).fetchone()
    assert inv["token"] not in row["token_hash"] and len(row["token_hash"]) == 64
    assert abs((row["expires_at"] - row["created_at"]) - 7 * 86400) < 5


def expire(invite_id):
    with get_db() as db:
        db.execute("UPDATE household_invites SET expires_at = ? WHERE id = ?", (time.time() - 1, invite_id))


def test_expired_invite_is_refused(env):
    inv = parent_invite(env)
    expire(inv["id"])
    view = env.get(f"/api/invites/{inv['token']}").json()
    assert view["valid"] is False and view["status"] == "expired"
    r = env.post(f"/api/invites/{inv['token']}/accept", json={"username": "newbie", "password": "Quiet-harbour", "pin": "1234"})
    assert r.status_code == 410
    with get_db() as db:
        assert db.execute("SELECT 1 FROM users WHERE username = 'newbie'").fetchone() is None
    assert env.get("/api/household/invites", headers=OWNER_A()).json()["invites"] == []


# --- accepting --------------------------------------------------------------------------------

NEW = {"username": "newbie", "password": "Quiet-harbour", "pin": "4321"}


def test_new_account_joins_as_parent_and_is_signed_in(env):
    inv = parent_invite(env)
    r = env.post(f"/api/invites/{inv['token']}/accept", json=NEW)
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["household"] == {"id": "hA", "name": "A family", "role": "parent"}
    uid = data["user"]["id"]
    assert members("hA")[uid] == "parent"
    me = env.get("/api/auth/me", headers={"Authorization": f"Bearer {data['token']}"}).json()
    assert me["household"]["id"] == "hA" and me["household"]["role"] == "parent"
    assert data["refreshToken"]
    # Single use: the same link now says used.
    assert env.get(f"/api/invites/{inv['token']}").json()["status"] == "used"
    again = env.post(f"/api/invites/{inv['token']}/accept", json={**NEW, "username": "another"})
    assert again.status_code == 410
    with get_db() as db:
        assert db.execute("SELECT 1 FROM users WHERE username = 'another'").fetchone() is None


def test_existing_adult_joins_without_a_new_account(env):
    inv = parent_invite(env)
    with get_db() as db:
        before = len(db.execute("SELECT id FROM users").fetchall())
    r = env.post(f"/api/invites/{inv['token']}/accept", headers=OWNER_B(), json={})
    assert r.status_code == 200, r.text
    assert "token" not in r.json() and r.json()["household"]["role"] == "parent"
    assert members("hA")["oB"] == "parent" and members("hB")["oB"] == "owner"
    with get_db() as db:
        assert len(db.execute("SELECT id FROM users").fetchall()) == before


def test_kids_can_never_accept(env):
    inv = parent_invite(env)
    r = env.post(f"/api/invites/{inv['token']}/accept", headers=KID_A(), json={})
    assert r.status_code == 403
    r = env.post(f"/api/invites/{start_invite(env)['token']}/accept", headers=as_user("kB", household_id="hB"), json={"household_name": "Mine"})
    assert r.status_code == 403
    assert "kA" not in {u for hid in ("hB",) for u in members(hid)}
    # The links were not burned.
    assert env.get(f"/api/invites/{inv['token']}").json()["valid"] is True


def test_already_a_member_does_not_burn_the_link(env):
    inv = parent_invite(env)
    assert env.post(f"/api/invites/{inv['token']}/accept", headers=PARENT_A(), json={}).status_code == 409
    assert env.get(f"/api/invites/{inv['token']}").json()["valid"] is True


def test_username_clash_does_not_burn_the_link(env):
    inv = parent_invite(env)
    # The invite joins family A: a name someone in A has clashes, one only B has does not.
    r = env.post(f"/api/invites/{inv['token']}/accept", json={**NEW, "username": "OWNERA"})
    assert r.status_code == 409
    assert env.get(f"/api/invites/{inv['token']}").json()["valid"] is True


def test_new_household_invite_creates_account_and_household(env):
    inv = start_invite(env)
    r = env.post(f"/api/invites/{inv['token']}/accept", json={**NEW, "household_name": "The Newbies"})
    assert r.status_code == 200, r.text
    hid = r.json()["household"]["id"]
    assert r.json()["household"]["role"] == "owner"
    assert list(members(hid).values()) == ["owner"]
    with get_db() as db:
        assert db.execute("SELECT name, owner_id FROM households WHERE id = ?", (hid,)).fetchone()["name"] == "The Newbies"
    assert env.post(f"/api/invites/{inv['token']}/accept", json={**NEW, "username": "n2", "household_name": "x"}).status_code == 410


def test_new_household_invite_needs_a_name_and_works_for_signed_in_adults(env):
    inv = start_invite(env)
    assert env.post(f"/api/invites/{inv['token']}/accept", json=NEW).status_code == 400
    r = env.post(f"/api/invites/{inv['token']}/accept", headers=PARENT_A(), json={"household_name": "Side family"})
    assert r.status_code == 200, r.text
    hid = r.json()["household"]["id"]
    assert members(hid) == {"pA": "owner"} and members("hA")["pA"] == "parent"


def test_accept_validates_new_account_fields(env):
    inv = parent_invite(env)
    for bad in ({"username": "n", "password": "Quiet-harbour", "pin": "1234"},
                {"username": "newbie", "password": "short", "pin": "1234"},
                {"username": "newbie", "password": "Hi-Newbie-77", "pin": "1234"},
                {"username": "newbie", "password": "Password1!", "pin": "1234"},
                {"username": "newbie", "password": "Quiet-harbour", "pin": "abcd"},
                {}):
        assert env.post(f"/api/invites/{inv['token']}/accept", json=bad).status_code == 400
    assert env.get(f"/api/invites/{inv['token']}").json()["valid"] is True


def test_invite_attempts_are_rate_limited(env):
    codes = [env.get(f"/api/invites/bad-{i}").status_code for i in range(12)]
    assert codes[:10] == [404] * 10 and codes[10] == 429
    assert env.post("/api/invites/bad/accept", json=NEW).status_code == 429


# --- sign-in ----------------------------------------------------------------------------------


def test_login_refuses_children(env):
    r = env.post("/api/auth/login", json={"username": "kidA", "password": "pw"})
    assert r.status_code == 403 and r.json()["detail"] == "Children sign in from the profile screen."
    # A wrong password looks the same as for anyone else, so child names can't be found by guessing.
    r = env.post("/api/auth/login", json={"username": "kidA", "password": "wrong"})
    assert r.status_code == 401 and r.json()["detail"] == "Invalid username or password"
    assert env.post("/api/auth/login", json={"username": "ownerA", "password": "pw"}).status_code == 200


def test_single_household_login_is_unchanged(env):
    r = env.post("/api/auth/login", json={"username": "ownerA", "password": "pw"}).json()
    assert r["needsHousehold"] is False and [h["id"] for h in r["households"]] == ["hA"]
    assert r["user"]["role"] == "parent" and r["token"]


def test_multi_household_login_and_switch(env):
    with get_db() as db:
        join(db, "hB", "oA", "parent")
    r = env.post("/api/auth/login", json={"username": "ownerA", "password": "pw"}).json()
    assert r["needsHousehold"] is True
    assert {h["id"] for h in r["households"]} == {"hA", "hB"}
    first = {"Authorization": f"Bearer {r['token']}"}
    assert env.get("/api/household/me", headers=first).json()["id"] == "hA"  # old clients keep working

    sw = env.post("/api/auth/household", headers=first, json={"id": "hB"})
    assert sw.status_code == 200, sw.text
    body = sw.json()
    assert body["household"] == {"id": "hB", "name": "B family", "role": "parent"} and body["refreshToken"]
    assert "lantern" in sw.headers.get("set-cookie", "").lower() or "set-cookie" in sw.headers
    second = {"Authorization": f"Bearer {body['token']}"}
    assert env.get("/api/household/me", headers=second).json() == {"id": "hB", "name": "B family", "role": "parent"}
    people = {m["id"] for m in env.get("/api/household", headers=second).json()["members"]}
    assert people == {"oB", "pB", "kB", "oA"}
    # Back again.
    assert env.post("/api/auth/household", headers=second, json={"id": "hA"}).json()["household"]["id"] == "hA"


def test_household_switch_refuses_strangers_kids_and_anonymous(env):
    assert env.post("/api/auth/household", headers=OWNER_A(), json={"id": "hB"}).status_code == 404
    assert env.post("/api/auth/household", headers=OWNER_A(), json={"id": "nope"}).status_code == 404
    assert env.post("/api/auth/household", headers=KID_A(), json={"id": "hA"}).status_code == 403
    assert env.post("/api/auth/household", json={"id": "hA"}).status_code == 401


# --- account rename and PIN -------------------------------------------------------------------


def test_rename_account(env):
    r = env.patch("/api/auth/me", headers=OWNER_A(), json={"username": "Alice"})
    assert r.status_code == 200 and r.json()["username"] == "Alice"
    assert env.post("/api/auth/login", json={"username": "Alice", "password": "pw"}).status_code == 200
    # Unique among the household's people, ignoring case; another household may use the same name.
    assert env.patch("/api/auth/me", headers=PARENT_A(), json={"username": "alice"}).status_code == 409
    assert env.patch("/api/auth/me", headers=PARENT_A(), json={"username": "OWNERB"}).status_code == 200
    assert env.patch("/api/auth/me", headers=PARENT_A(), json={"username": "x"}).status_code == 400
    # Changing only the case of your own name is fine.
    assert env.patch("/api/auth/me", headers=OWNER_A(), json={"username": "ALICE"}).status_code == 200


def test_change_pin_needs_current_pin(env):
    me = lambda **kw: env.patch("/api/auth/me", headers=OWNER_A(), json=kw)  # noqa: E731
    assert me(new_pin="9999").status_code == 403
    assert me(current_pin="0000", new_pin="9999").status_code == 403
    assert me(current_pin="1111", new_pin="12").status_code == 400
    assert me(current_pin="1111", new_pin="123456789").status_code == 400
    assert me(current_pin="1111", new_pin="12ab").status_code == 400
    assert me().status_code == 400
    r = me(current_pin="1111", new_pin="987654")
    assert r.status_code == 200 and r.json()["hasParentPin"] is True
    with get_db() as db:
        assert verify_secret("987654", db.execute("SELECT parent_pin_hash FROM users WHERE id = 'oA'").fetchone()[0])
        assert verify_secret("2222", db.execute("SELECT parent_pin_hash FROM users WHERE id = 'pA'").fetchone()[0])


def test_wrong_current_pin_is_rate_limited(env):
    codes = [env.patch("/api/auth/me", headers=OWNER_A(), json={"current_pin": "0", "new_pin": "9999"}).status_code for _ in range(6)]
    assert codes[:5] == [403] * 5 and codes[5] == 429


def test_children_cannot_rename_or_change_pin(env):
    assert env.patch("/api/auth/me", headers=KID_A(), json={"username": "newkid"}).status_code == 403
    assert env.patch("/api/auth/me", headers=KID_A(), json={"new_pin": "1234"}).status_code == 403
    assert env.patch("/api/auth/me", json={"username": "x1"}).status_code == 401


# --- server admin: household named in the link ------------------------------------------------


def named_invite(env, name="The Presets"):  # noqa: F811
    r = env.post("/api/admin/household-invites", headers=ROOT(), json={"name": name})
    assert r.status_code == 200, r.text
    return r.json()


def test_named_invite_create_list_peek_and_revoke(env):
    inv = named_invite(env, "  The Presets ")
    assert inv["householdName"] == "The Presets"
    listed = env.get("/api/admin/household-invites", headers=ROOT()).json()["invites"]
    assert listed[0]["householdName"] == "The Presets" and "token" not in listed[0]
    peek = env.get(f"/api/invites/{inv['token']}").json()
    assert peek["kind"] == "new_household" and peek["householdName"] == "The Presets" and peek["valid"] is True
    assert env.delete(f"/api/admin/household-invites/{inv['id']}", headers=ROOT()).status_code == 200
    assert env.get(f"/api/invites/{inv['token']}").status_code == 404


def test_named_invite_is_server_admin_only_and_validates_name(env):
    assert env.post("/api/admin/household-invites", headers=OWNER_A(), json={"name": "x"}).status_code == 403
    assert env.post("/api/admin/household-invites", headers=ROOT(), json={"name": "   "}).status_code == 400
    assert env.post("/api/admin/household-invites", headers=ROOT(), json={"name": "x" * 61}).status_code == 400


def test_named_invite_new_account_becomes_owner_with_preset_name(env):
    inv = named_invite(env)
    # No household_name needed; one sent by the person is ignored.
    r = env.post(f"/api/invites/{inv['token']}/accept", json={**NEW, "household_name": "Something else"})
    assert r.status_code == 200, r.text
    hid = r.json()["household"]["id"]
    assert r.json()["household"]["name"] == "The Presets" and r.json()["household"]["role"] == "owner"
    assert list(members(hid).values()) == ["owner"] and r.json()["token"]
    # Gone from the waiting list, and the link cannot be used twice.
    assert env.get("/api/admin/household-invites", headers=ROOT()).json()["invites"] == []
    assert env.post(f"/api/invites/{inv['token']}/accept", json={**NEW, "username": "n2"}).status_code == 410


def test_named_invite_existing_account_makes_no_second_account(env):
    inv = named_invite(env)
    with get_db() as db:
        before = db.execute("SELECT COUNT(*) AS n FROM users").fetchone()["n"]
    r = env.post(f"/api/invites/{inv['token']}/accept", headers=PARENT_A(), json={})
    assert r.status_code == 200, r.text
    hid = r.json()["household"]["id"]
    assert r.json()["household"]["name"] == "The Presets" and "token" not in r.json()
    assert members(hid) == {"pA": "owner"}
    with get_db() as db:
        assert db.execute("SELECT COUNT(*) AS n FROM users").fetchone()["n"] == before


def test_named_invite_refuses_children_and_expired(env):
    inv = named_invite(env)
    assert env.post(f"/api/invites/{inv['token']}/accept", headers=KID_A(), json={}).status_code == 403
    with get_db() as db:
        db.execute("UPDATE household_invites SET expires_at = ? WHERE id = ?", (time.time() - 1, inv["id"]))
    assert env.post(f"/api/invites/{inv['token']}/accept", json=NEW).status_code == 410
    assert env.get("/api/admin/household-invites", headers=ROOT()).json()["invites"] == []


def test_invite_table_gets_household_name_column_on_an_old_database(env):
    from backend.households import init_households

    with get_db() as db:
        db.execute("ALTER TABLE household_invites DROP COLUMN household_name")
        init_households(db)
        init_households(db)
        assert any(c["name"] == "household_name" for c in db.execute("PRAGMA table_info(household_invites)"))
