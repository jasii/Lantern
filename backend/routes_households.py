"""The signed-in person's household: its details and its people.

Managing children and parents is in routes_streams (`/api/admin/users`), scoped to the active household.
"""
from __future__ import annotations

import sqlite3
import time
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from pydantic import BaseModel, Field

from . import submissions
from .auth import (
    create_access_token,
    end_household_sessions,
    create_refresh_token,
    get_client_ip,
    get_optional_user,
    refuse_token,
    require_admin,
    require_household_adult,
    require_member,
    require_owner,
    require_session_admin,
    require_session_owner,
    require_user,
    set_session_cookie,
)
from .avatar_photos import avatar_url, delete_avatar
from .db import get_db, hash_secret
from .player_layout import resolve
from .households import (
    clean_household_name,
    clean_password,
    clean_pin,
    clean_username,
    create_adult,
    create_household,
    create_invite,
    hand_over,
    hash_token,
    legacy_role,
    memberships,
    pending_invites,
    begin_write,
    ensure_name_free,
)
from .ratelimit import InviteAttempt
from .routes_family import revoke_household_devices, revoke_user_devices

router = APIRouter(prefix="/api", tags=["households"])


@router.get("/households")
def my_households(user: dict[str, Any] = Depends(require_user)):
    """Every household this account belongs to, and which one is active."""
    with get_db() as db:
        return {"households": memberships(db, user["id"]), "active": user.get("household_id")}


@router.get("/household")
def household(user: dict[str, Any] = Depends(require_household_adult)):
    """The active household and its people. Nothing from other households is ever returned."""
    with get_db() as db:
        row = db.execute("SELECT id, name, owner_id, created_at FROM households WHERE id = ?", (user["household_id"],)).fetchone()
        if not row:
            raise HTTPException(status_code=404, detail="Family not found")
        people = db.execute(
            """
            SELECT u.id, u.username, m.role, u.avatar, u.color, u.is_active, (u.parent_pin_hash IS NOT NULL) AS has_pin,
                   u.quiet_start, u.quiet_end, u.daily_limit_minutes, u.require_approval, u.age_filter
            FROM household_members m JOIN users u ON u.id = m.user_id
            WHERE m.household_id = ?
            ORDER BY CASE m.role WHEN 'owner' THEN 0 WHEN 'parent' THEN 1 ELSE 2 END, u.username COLLATE NOCASE
            """,
            (user["household_id"],),
        ).fetchall()
    return {
        "household": {"id": row["id"], "name": row["name"], "ownerId": row["owner_id"], "role": user["household_role"]},
        "members": [{**dict(p), "avatarUrl": avatar_url(p["id"])} for p in people],
    }


@router.get("/household/me")
def household_me(user: dict[str, Any] = Depends(require_member)):
    """Just the active household's id, name and the caller's role in it (children included)."""
    with get_db() as db:
        row = db.execute("SELECT id, name FROM households WHERE id = ?", (user["household_id"],)).fetchone()
    if not row:
        raise HTTPException(status_code=404, detail="Family not found")
    return {"id": row["id"], "name": row["name"], "role": user["household_role"]}


# ---------------------------------------------------------------------------
# Owner: name, parents, invites, ownership
# ---------------------------------------------------------------------------


class RenameRequest(BaseModel):
    name: str


class UserRef(BaseModel):
    user_id: str


class OwnerAccount(BaseModel):
    username: str
    password: str
    pin: str


class CreateHouseholdRequest(BaseModel):
    name: str
    owner: OwnerAccount


class OwnerInviteRequest(BaseModel):
    name: str | None = None


class DeleteHouseholdRequest(BaseModel):
    confirm: bool = False


class AcceptInviteRequest(BaseModel):
    username: str | None = Field(default=None, max_length=200)
    password: str | None = Field(default=None, max_length=1024)
    pin: str | None = Field(default=None, max_length=1024)
    household_name: str | None = Field(default=None, max_length=200)


@router.patch("/household")
def rename_household(body: RenameRequest, owner: dict[str, Any] = Depends(require_owner)):
    name = clean_household_name(body.name)
    with get_db() as db:
        db.execute("UPDATE households SET name = ? WHERE id = ?", (name, owner["household_id"]))
    return {"id": owner["household_id"], "name": name}


@router.post("/household/invites")
def create_parent_invite(owner: dict[str, Any] = Depends(require_session_owner)):
    """A single-use link that adds a parent to this household. The token is only shown here."""
    with get_db() as db:
        return create_invite(db, "join_parent", owner["household_id"], owner["id"])


@router.get("/household/invites")
def list_parent_invites(owner: dict[str, Any] = Depends(require_owner)):
    with get_db() as db:
        return {"invites": pending_invites(db, "join_parent", owner["household_id"])}


@router.delete("/household/invites/{invite_id}")
def revoke_parent_invite(invite_id: str, owner: dict[str, Any] = Depends(require_session_owner)):
    with get_db() as db:
        cur = db.execute(
            "DELETE FROM household_invites WHERE id = ? AND household_id = ? AND kind = 'join_parent'",
            (invite_id, owner["household_id"]),
        )
        if not cur.rowcount:
            raise HTTPException(status_code=404, detail="Invite not found")
    return {"ok": True}


@router.delete("/household/parents/{user_id}")
def remove_parent(user_id: str, owner: dict[str, Any] = Depends(require_session_owner)):
    """Take a parent out of this household. Their account stays, and so do their other households."""
    with get_db() as db:
        row = db.execute(
            "SELECT role FROM household_members WHERE household_id = ? AND user_id = ?", (owner["household_id"], user_id)
        ).fetchone()
        if not row or row["role"] == "kid":
            raise HTTPException(status_code=404, detail="Parent not found")
        if row["role"] == "owner":
            raise HTTPException(status_code=400, detail="Hand over ownership first")
        db.execute("DELETE FROM household_members WHERE household_id = ? AND user_id = ?", (owner["household_id"], user_id))
    # Tablets they set up for this family stop working, and so do their sign-ins tied to it.
    revoke_user_devices(user_id, owner["household_id"])
    end_household_sessions(user_id, owner["household_id"])
    return {"ok": True}


@router.post("/household/owner")
def hand_over_ownership(body: UserRef, owner: dict[str, Any] = Depends(require_session_owner)):
    """Hand ownership to another parent of this household; the caller becomes a parent."""
    with get_db() as db:
        hand_over(db, owner["household_id"], body.user_id)
    return {"ok": True, "ownerId": body.user_id}


# ---------------------------------------------------------------------------
# Server admin: households and "start a household" links
# ---------------------------------------------------------------------------


def _household_row(db: sqlite3.Connection, household_id: str) -> sqlite3.Row:
    row = db.execute(
        """
        SELECT h.id, h.name, h.owner_id, h.created_at, u.username AS owner_username,
               (SELECT COUNT(*) FROM household_members WHERE household_id = h.id AND role != 'kid') AS adults,
               (SELECT COUNT(*) FROM household_members WHERE household_id = h.id AND role = 'kid') AS kids
        FROM households h LEFT JOIN users u ON u.id = h.owner_id WHERE h.id = ?
        """,
        (household_id,),
    ).fetchone()
    if not row:
        raise HTTPException(status_code=404, detail="Family not found")
    return row


def _household_view(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": row["id"],
        "name": row["name"],
        "ownerId": row["owner_id"],
        "ownerUsername": row["owner_username"],
        "adults": row["adults"],
        "children": row["kids"],
        "createdAt": row["created_at"],
    }


@router.get("/admin/households")
def admin_list_households(admin: dict[str, Any] = Depends(require_admin)):
    """Names, owners and head counts only; nothing from inside a household."""
    with get_db() as db:
        ids = [r["id"] for r in db.execute("SELECT id FROM households ORDER BY created_at, id").fetchall()]
        return {"households": [_household_view(_household_row(db, i)) for i in ids]}


@router.post("/admin/households")
def admin_create_household(body: CreateHouseholdRequest, admin: dict[str, Any] = Depends(require_session_admin)):
    name = clean_household_name(body.name)
    username = clean_username(body.owner.username)
    password = clean_password(body.owner.password, username)
    pin = clean_pin(body.owner.pin)
    with get_db() as db:
        # A new family: no one in it yet, so the name can't be taken.
        begin_write(db)
        owner_id = create_adult(db, username, hash_secret(password), hash_secret(pin))
        hid = create_household(db, name, owner_id)
        return _household_view(_household_row(db, hid))


@router.patch("/admin/households/{household_id}")
def admin_rename_household(household_id: str, body: RenameRequest, admin: dict[str, Any] = Depends(require_admin)):
    name = clean_household_name(body.name)
    with get_db() as db:
        _household_row(db, household_id)
        db.execute("UPDATE households SET name = ? WHERE id = ?", (name, household_id))
        return _household_view(_household_row(db, household_id))


@router.post("/admin/households/{household_id}/owner")
def admin_change_owner(household_id: str, body: UserRef, admin: dict[str, Any] = Depends(require_session_admin)):
    with get_db() as db:
        _household_row(db, household_id)
        hand_over(db, household_id, body.user_id)
        return _household_view(_household_row(db, household_id))


@router.delete("/admin/households/{household_id}")
def admin_delete_household(
    household_id: str, body: DeleteHouseholdRequest, admin: dict[str, Any] = Depends(require_session_admin)
):
    """Delete the household, its children and their data. Adults stay as accounts. Needs {"confirm": true}."""
    if not body.confirm:
        raise HTTPException(status_code=400, detail="Send confirm: true to delete this family and its children")
    with get_db() as db:
        _household_row(db, household_id)
    # Its home devices go too (and their sessions), so no device is left signing in to a gone household.
    revoke_household_devices(household_id)
    with get_db() as db:
        kids = [
            r["user_id"]
            for r in db.execute(
                "SELECT user_id FROM household_members WHERE household_id = ? AND role = 'kid'", (household_id,)
            ).fetchall()
        ]
        # Children cannot be in two households, so their accounts and data go with it.
        waiting = [r["id"] for r in db.execute("SELECT id FROM card_submissions WHERE household_id = ?", (household_id,))]
        db.execute("DELETE FROM households WHERE id = ?", (household_id,))
        for kid in kids:
            # activity_logs has no foreign key, so clear it by hand; the rest cascades with the account.
            db.execute("DELETE FROM activity_logs WHERE user_id = ?", (kid,))
            db.execute("DELETE FROM users WHERE id = ?", (kid,))
            delete_avatar(kid)
    # Cards that were waiting for this family go too (their rows went with it).
    for submission_id in waiting:
        submissions.remove_files(submission_id)
    return {"ok": True, "childrenDeleted": len(kids)}


@router.post("/admin/household-invites")
def admin_create_household_invite(
    body: OwnerInviteRequest | None = None, admin: dict[str, Any] = Depends(require_session_admin)
):
    """A single-use "start a household" link. The token is only shown here.

    With a name, the household is created with that name when the link is used, and the person who
    uses it owns it. Without one, they name the household themselves.
    """
    name = clean_household_name(body.name) if body and body.name is not None else None
    with get_db() as db:
        return create_invite(db, "new_household", None, admin["id"], name)


@router.get("/admin/household-invites")
def admin_list_household_invites(admin: dict[str, Any] = Depends(require_admin)):
    with get_db() as db:
        return {"invites": pending_invites(db, "new_household", None)}


@router.delete("/admin/household-invites/{invite_id}")
def admin_revoke_household_invite(invite_id: str, admin: dict[str, Any] = Depends(require_session_admin)):
    with get_db() as db:
        cur = db.execute("DELETE FROM household_invites WHERE id = ? AND kind = 'new_household'", (invite_id,))
        if not cur.rowcount:
            raise HTTPException(status_code=404, detail="Invite not found")
    return {"ok": True}


# ---------------------------------------------------------------------------
# Invite links (public to look at, adults only to accept)
# ---------------------------------------------------------------------------


def _find_invite(db: sqlite3.Connection, token: str) -> sqlite3.Row:
    row = db.execute("SELECT * FROM household_invites WHERE token_hash = ?", (hash_token(token),)).fetchone()
    if not row:
        raise HTTPException(status_code=404, detail="This link is not valid")
    return row


def _invite_state(row: sqlite3.Row) -> str:
    if row["used_at"] is not None:
        return "used"
    if row["expires_at"] <= time.time():
        return "expired"
    return "valid"


@router.get("/invites/{token}")
def look_at_invite(token: str, request: Request):
    attempt = InviteAttempt(get_client_ip(request))
    with get_db() as db:
        row = _find_invite(db, token)
        name = row["household_name"] if row["kind"] == "new_household" else None
        if row["kind"] == "join_parent" and row["household_id"]:
            h = db.execute("SELECT name FROM households WHERE id = ?", (row["household_id"],)).fetchone()
            name = h["name"] if h else None
    state = _invite_state(row)
    if state == "valid":
        attempt.succeeded()
    return {"kind": row["kind"], "householdName": name, "valid": state == "valid", "status": state}


@router.post("/invites/{token}/accept")
def accept_invite(token: str, body: AcceptInviteRequest, request: Request, response: Response):
    """Use a link once.

    Signed in as an adult: join (join_parent) or start a household (new_household, needs household_name
    unless the link already carries one).
    Not signed in: send username, password and pin to make an account too; that signs the new account in.
    Children can never accept.
    """
    attempt = InviteAttempt(get_client_ip(request))
    user = get_optional_user(request)
    if user and (user.get("locked") or user.get("household_role") == "kid"):
        raise HTTPException(status_code=403, detail="Children cannot accept invites")
    if user:
        # Joining a family changes the account, so an API token can't do it.
        refuse_token(user)
    with get_db() as db:
        # Check the name and write it under one lock: the database no longer enforces it.
        begin_write(db)
        invite = _find_invite(db, token)
        state = _invite_state(invite)
        if state != "valid":
            raise HTTPException(status_code=410, detail="This link has already been used" if state == "used" else "This link has expired")
        kind = invite["kind"]
        household_name = None
        if kind == "new_household":
            # A name set when the link was made wins; otherwise the person accepting names it.
            household_name = invite["household_name"] or clean_household_name(body.household_name)
        if kind == "join_parent":
            target = db.execute("SELECT id FROM households WHERE id = ?", (invite["household_id"],)).fetchone()
            if not target:
                raise HTTPException(status_code=404, detail="This family no longer exists")

        new_account = user is None
        if new_account:
            username = clean_username(body.username)
            password = clean_password(body.password, username)
            pin = clean_pin(body.pin)
            if kind == "join_parent":
                ensure_name_free(db, username, [invite["household_id"]])
        else:
            if any(m["role"] == "kid" for m in memberships(db, user["id"])):
                raise HTTPException(status_code=403, detail="Children cannot accept invites")
            if not user.get("parent_pin_hash"):
                # Adults always have a PIN; set one now if an older account never did.
                pin = clean_pin(body.pin)
            else:
                pin = None

        # Mark it used first, in the same transaction: a second request finds it gone.
        claimed = db.execute(
            "UPDATE household_invites SET used_at = ? WHERE id = ? AND used_at IS NULL AND expires_at > ?",
            (time.time(), invite["id"], time.time()),
        )
        if not claimed.rowcount:
            raise HTTPException(status_code=410, detail="This link has already been used")

        if new_account:
            uid = create_adult(db, username, hash_secret(password), hash_secret(pin))
            account = {"id": uid, "username": username, "max_volume": 100, "is_server_admin": 0, "role": "parent"}
        else:
            uid = user["id"]
            account = {"id": uid, "username": user["username"], "max_volume": user["max_volume"]}
            if pin:
                db.execute("UPDATE users SET parent_pin_hash = ? WHERE id = ?", (hash_secret(pin), uid))

        if kind == "new_household":
            household_id = create_household(db, household_name, uid)
            role = "owner"
        else:
            household_id = invite["household_id"]
            if db.execute(
                "SELECT 1 FROM household_members WHERE household_id = ? AND user_id = ?", (household_id, uid)
            ).fetchone():
                # Roll back so the link is not burned by someone already inside.
                raise HTTPException(status_code=409, detail="You are already in this family")
            if not new_account:
                # Joining a family that already has someone by this name is refused (not burning the link).
                ensure_name_free(db, account["username"], [household_id], uid)
            db.execute(
                "INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'parent', ?)",
                (household_id, uid, time.time()),
            )
            role = "parent"
        db.execute("UPDATE household_invites SET used_by = ? WHERE id = ?", (uid, invite["id"]))
        name_row = db.execute("SELECT name FROM households WHERE id = ?", (household_id,)).fetchone()

    attempt.succeeded()
    result: dict[str, Any] = {"household": {"id": household_id, "name": name_row["name"], "role": role}}
    if new_account:
        # A new account is signed straight in to the household it just joined. An existing account keeps
        # its session and switches with POST /api/auth/household.
        legacy = legacy_role(False, role, "parent")
        access = create_access_token(uid, username, legacy, household_id=household_id)
        result.update(
            token=access,
            refreshToken=create_refresh_token(uid, username, legacy, household_id=household_id),
            user={"id": uid, "username": username, "role": legacy, "maxVolume": 100, "playerLayout": resolve(None)},
        )
        set_session_cookie(request, response, access)
    return result
