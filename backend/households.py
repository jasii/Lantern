"""Households: who belongs to which family, and what each role may do there.

A household has one owner, any number of parents and children. A child lives in exactly one
household. An adult can belong to several; a session carries the one that is active
(the `household_id` token claim). The server admin is a flag on the account and is separate
from household roles.
"""
from __future__ import annotations

import hashlib
import secrets
import sqlite3
import time
import uuid
from typing import Any

from fastapi import HTTPException

from .db import get_db, get_setting, set_setting
from .passwords import password_problem
from .sharing import share_every_card

ROLES = ("owner", "parent", "kid")
ADULT_ROLES = ("owner", "parent")


def init_households(db: sqlite3.Connection) -> None:
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS households (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            owner_id TEXT NOT NULL REFERENCES users(id),
            created_at REAL NOT NULL
        );

        CREATE TABLE IF NOT EXISTS household_members (
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            role TEXT NOT NULL CHECK (role IN ('owner', 'parent', 'kid')),
            joined_at REAL NOT NULL,
            PRIMARY KEY (household_id, user_id)
        );
        -- A household has exactly one owner, and a child lives in exactly one household.
        CREATE UNIQUE INDEX IF NOT EXISTS idx_household_one_owner ON household_members(household_id) WHERE role = 'owner';
        CREATE UNIQUE INDEX IF NOT EXISTS idx_household_kid_once ON household_members(user_id) WHERE role = 'kid';
        CREATE INDEX IF NOT EXISTS idx_household_members_user ON household_members(user_id);

        -- Which cards a household's parents let its children see. Replaces the single shared card_approvals.
        CREATE TABLE IF NOT EXISTS household_approvals (
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            card_slug TEXT NOT NULL,
            approved_by TEXT NOT NULL,
            approved_at REAL NOT NULL,
            PRIMARY KEY (household_id, card_slug)
        );

        -- Single-use links: a server admin's "start a household" link, or an owner's "join as parent" link.
        -- Only the hash of the token is stored; the token itself is shown once, when the link is made.
        CREATE TABLE IF NOT EXISTS household_invites (
            id TEXT PRIMARY KEY,
            token_hash TEXT NOT NULL UNIQUE,
            kind TEXT NOT NULL CHECK (kind IN ('new_household', 'join_parent')),
            household_id TEXT REFERENCES households(id) ON DELETE CASCADE,
            created_by TEXT NOT NULL,
            created_at REAL NOT NULL,
            expires_at REAL NOT NULL,
            used_at REAL,
            used_by TEXT
        );
        CREATE INDEX IF NOT EXISTS idx_household_invites_household ON household_invites(household_id);
        """
    )
    from .sharing import init_sharing

    init_sharing(db)
    if not any(c["name"] == "is_server_admin" for c in db.execute("PRAGMA table_info(users)")):
        db.execute("ALTER TABLE users ADD COLUMN is_server_admin INTEGER NOT NULL DEFAULT 0")
    if not any(c["name"] == "household_name" for c in db.execute("PRAGMA table_info(household_invites)")):
        # A "new_household" link made by the server admin can carry the name of the household it starts.
        db.execute("ALTER TABLE household_invites ADD COLUMN household_name TEXT")
    migrate_households(db)
    init_family_devices(db)


def init_family_devices(db: sqlite3.Connection) -> None:
    """Home devices belong to one household. Devices made before households go to the migrated one."""
    if not any(c["name"] == "household_id" for c in db.execute("PRAGMA table_info(family_devices)")):
        db.execute("ALTER TABLE family_devices ADD COLUMN household_id TEXT REFERENCES households(id) ON DELETE CASCADE")
    db.execute("CREATE INDEX IF NOT EXISTS idx_family_devices_household ON family_devices(household_id)")
    db.execute(
        """
        UPDATE family_devices SET household_id = COALESCE(
            (SELECT m.household_id FROM household_members m
             WHERE m.user_id = family_devices.created_by AND m.role IN ('owner', 'parent')
             ORDER BY m.joined_at LIMIT 1),
            (SELECT id FROM households ORDER BY created_at, rowid LIMIT 1)
        ) WHERE household_id IS NULL
        """
    )
    from .home_devices import init_home_devices  # here, because it needs auth, which needs this module

    init_home_devices(db)


def migrate_households(db: sqlite3.Connection) -> None:
    """Put today's accounts into one household. Runs once; never touches progress, rules or other data."""
    if get_setting(db, "households_migrated", "0") == "1":
        return
    admins = db.execute("SELECT id, username FROM users WHERE role = 'admin' ORDER BY created_at, rowid").fetchall()
    if not admins:
        # Nothing to own a household yet; try again on the next start.
        return
    now = time.time()
    db.execute("UPDATE users SET is_server_admin = 1 WHERE role = 'admin'")
    hid = f"hh-{uuid.uuid4().hex[:10]}"
    first = admins[0]
    db.execute(
        "INSERT INTO households (id, name, owner_id, created_at, auto_new_cards) VALUES (?, ?, ?, ?, 1)",
        (hid, f"{first['username']}'s family", first["id"], now),
    )
    db.execute(
        "INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'owner', ?)",
        (hid, first["id"], now),
    )
    for extra in admins[1:]:
        db.execute(
            "INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'parent', ?)",
            (hid, extra["id"], now),
        )
    for kid in db.execute("SELECT id FROM users WHERE role != 'admin'").fetchall():
        db.execute(
            "INSERT OR IGNORE INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'kid', ?)",
            (hid, kid["id"], now),
        )
    # Approvals made so far belong to the household that made them.
    db.execute(
        "INSERT OR IGNORE INTO household_approvals (household_id, card_slug, approved_by, approved_at) "
        "SELECT ?, card_slug, approved_by, approved_at FROM card_approvals",
        (hid,),
    )
    set_setting(db, "households_migrated", "1")


UNUSABLE_PASSWORD = "!"


def unusable_password_hash() -> str:
    """A hash no password matches; children sign in through the picker only."""
    return UNUSABLE_PASSWORD


# ---------------------------------------------------------------------------
# Queries
# ---------------------------------------------------------------------------


def memberships(db: sqlite3.Connection, user_id: str) -> list[dict[str, Any]]:
    rows = db.execute(
        """
        SELECT h.id, h.name, m.role FROM household_members m
        JOIN households h ON h.id = m.household_id
        WHERE m.user_id = ? ORDER BY m.joined_at, h.created_at, h.id
        """,
        (user_id,),
    ).fetchall()
    return [dict(r) for r in rows]


def household_of(user_id: str) -> str | None:
    """The user's first household (the only one for a child)."""
    with get_db() as db:
        rows = memberships(db, user_id)
    return rows[0]["id"] if rows else None


def role_in(db: sqlite3.Connection, user_id: str, household_id: str | None) -> str | None:
    if not household_id:
        return None
    row = db.execute(
        "SELECT role FROM household_members WHERE household_id = ? AND user_id = ?", (household_id, user_id)
    ).fetchone()
    return row["role"] if row else None


def resolve_active(db: sqlite3.Connection, user_id: str, claim: str | None) -> tuple[str | None, str | None]:
    """The active household and the user's role in it.

    A token's claim is used when the user still belongs there; without one (older sessions) the
    user's first household is used, so nobody is signed out by the upgrade.
    """
    if claim:
        role = role_in(db, user_id, claim)
        if role:
            return claim, role
    rows = memberships(db, user_id)
    if rows:
        return rows[0]["id"], rows[0]["role"]
    return None, None


def legacy_role(is_server_admin: bool, household_role: str | None, stored: str | None) -> str:
    """The old `role` field clients still read: admin, kid, or parent for a household adult."""
    if is_server_admin:
        return "admin"
    if household_role == "kid":
        return "kid"
    if household_role in ADULT_ROLES:
        return "parent"
    return stored or "kid"


def member_ids(db: sqlite3.Connection, household_id: str, roles: tuple[str, ...] = ROLES) -> set[str]:
    marks = ",".join("?" for _ in roles)
    rows = db.execute(
        f"SELECT user_id FROM household_members WHERE household_id = ? AND role IN ({marks})",
        (household_id, *roles),
    ).fetchall()
    return {r["user_id"] for r in rows}


def household_adults(db: sqlite3.Connection, household_id: str) -> list[sqlite3.Row]:
    """Active adults of a household, with their PIN hash."""
    return db.execute(
        """
        SELECT u.id, u.username, u.parent_pin_hash FROM household_members m
        JOIN users u ON u.id = m.user_id
        WHERE m.household_id = ? AND m.role IN ('owner', 'parent') AND u.is_active = 1
        """,
        (household_id,),
    ).fetchall()


def is_child_account(household_role: str | None, mine: list[dict[str, Any]], stored_role: str | None, server_admin: bool) -> bool:
    """True for children, who never sign in with a password (also an old kid not yet in a household)."""
    return household_role == "kid" or (not mine and stored_role == "kid" and not server_admin)


def list_user_households(user_id: str) -> list[dict[str, Any]]:
    with get_db() as db:
        return memberships(db, user_id)


# ---------------------------------------------------------------------------
# Invites and account rules
# ---------------------------------------------------------------------------

INVITE_DAYS = 7


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def create_invite(
    db: sqlite3.Connection, kind: str, household_id: str | None, created_by: str, household_name: str | None = None
) -> dict[str, Any]:
    """Make a single-use link. The raw token is returned once and never stored.

    household_name (new_household only) presets the name of the household the person who accepts will own.
    """
    token = secrets.token_urlsafe(32)
    now = time.time()
    invite_id = f"inv-{uuid.uuid4().hex[:10]}"
    expires = now + INVITE_DAYS * 86400
    db.execute(
        "INSERT INTO household_invites (id, token_hash, kind, household_id, created_by, created_at, expires_at, household_name) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        (invite_id, hash_token(token), kind, household_id, created_by, now, expires, household_name),
    )
    return {
        "id": invite_id,
        "token": token,
        "kind": kind,
        "householdId": household_id,
        "householdName": household_name,
        "expiresAt": expires,
    }


def invite_view(row: sqlite3.Row) -> dict[str, Any]:
    """An invite as listed to the person who made it: no token, since only its hash is kept."""
    return {
        "id": row["id"],
        "kind": row["kind"],
        "householdId": row["household_id"],
        "householdName": row["household_name"],
        "createdAt": row["created_at"],
        "expiresAt": row["expires_at"],
    }


def pending_invites(db: sqlite3.Connection, kind: str, household_id: str | None) -> list[dict[str, Any]]:
    if household_id is None:
        rows = db.execute(
            "SELECT * FROM household_invites WHERE kind = ? AND used_at IS NULL AND expires_at > ? ORDER BY created_at DESC",
            (kind, time.time()),
        ).fetchall()
    else:
        rows = db.execute(
            "SELECT * FROM household_invites WHERE kind = ? AND household_id = ? AND used_at IS NULL AND expires_at > ? "
            "ORDER BY created_at DESC",
            (kind, household_id, time.time()),
        ).fetchall()
    return [invite_view(r) for r in rows]


def clean_username(value: str | None) -> str:
    name = (value or "").strip()
    if not 2 <= len(name) <= 40:
        raise HTTPException(status_code=400, detail="Username must be 2 to 40 characters")
    return name


def clean_pin(value: str | None) -> str:
    pin = (value or "").strip()
    if not (pin.isascii() and pin.isdigit() and 4 <= len(pin) <= 8):
        raise HTTPException(status_code=400, detail="PIN must be 4 to 8 digits")
    return pin


def clean_password(value: str | None, *names: str | None, what: str = "Password") -> str:
    """A new password for the person who signs in with `names`, refused when it breaks the rule in `passwords.py`."""
    problem = password_problem(value, *names, what=what)
    if problem or value is None:
        raise HTTPException(status_code=400, detail=problem)
    return value


def clean_household_name(value: str | None) -> str:
    name = (value or "").strip()
    if not 1 <= len(name) <= 60:
        raise HTTPException(status_code=400, detail="Family name must be 1 to 60 characters")
    return name


NAME_TAKEN = "Someone in this family already uses that name"


def begin_write(db: sqlite3.Connection) -> None:
    """Take the database's write lock now. A name check and the write that depends on it must happen under one lock,
    because the database no longer stops two people with the same name from being added to a family."""
    if not db.in_transaction:
        db.execute("BEGIN IMMEDIATE")


def name_taken_in(
    db: sqlite3.Connection, name: str, household_ids: list[str] | tuple[str, ...], exclude_id: str | None = None
) -> bool:
    """Whether someone already uses `name` (ignoring case) among the members of any of these families.

    With no family, it is the accounts that belong to no family (server admins) that are compared. Names are
    only unique inside one family, so an account in another family never counts.
    """
    ids = [h for h in household_ids if h]
    if ids:
        marks = ",".join("?" for _ in ids)
        row = db.execute(
            f"""
            SELECT 1 FROM users u WHERE u.username = ? COLLATE NOCASE AND u.id != ?
            AND EXISTS (SELECT 1 FROM household_members m WHERE m.user_id = u.id AND m.household_id IN ({marks}))
            LIMIT 1
            """,
            (name, exclude_id or "", *ids),
        ).fetchone()
    else:
        row = db.execute(
            """
            SELECT 1 FROM users u WHERE u.username = ? COLLATE NOCASE AND u.id != ?
            AND NOT EXISTS (SELECT 1 FROM household_members m WHERE m.user_id = u.id) LIMIT 1
            """,
            (name, exclude_id or ""),
        ).fetchone()
    return row is not None


def ensure_name_free(
    db: sqlite3.Connection, name: str, household_ids: list[str] | tuple[str, ...], exclude_id: str | None = None
) -> None:
    """409 when the name is taken in one of these families. The text never says whether it exists elsewhere."""
    if name_taken_in(db, name, household_ids, exclude_id):
        raise HTTPException(status_code=409, detail=NAME_TAKEN)


def household_ids_of(db: sqlite3.Connection, user_id: str) -> list[str]:
    return [r["household_id"] for r in db.execute("SELECT household_id FROM household_members WHERE user_id = ?", (user_id,))]


def family_names(db: sqlite3.Connection) -> dict[str, list[str]]:
    """Each person's family names, for server-admin views that list people (the same name can belong to several people)."""
    out: dict[str, list[str]] = {}
    for r in db.execute(
        "SELECT m.user_id, h.name FROM household_members m JOIN households h ON h.id = m.household_id "
        "ORDER BY m.joined_at, h.created_at, h.id"
    ).fetchall():
        out.setdefault(r["user_id"], []).append(r["name"])
    return out


def create_adult(db: sqlite3.Connection, username: str, password_hash: str, pin_hash: str) -> str:
    uid = f"usr-{uuid.uuid4().hex[:10]}"
    db.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, max_volume, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, 'parent', ?, 100, 1, ?, 0)",
        (uid, username, password_hash, pin_hash, time.time()),
    )
    return uid


def create_household(db: sqlite3.Connection, name: str, owner_id: str) -> str:
    """A new household starts with every card and gets new ones automatically; the server admin can narrow that later."""
    hid = f"hh-{uuid.uuid4().hex[:10]}"
    now = time.time()
    db.execute(
        "INSERT INTO households (id, name, owner_id, created_at, auto_new_cards) VALUES (?, ?, ?, ?, 1)",
        (hid, name, owner_id, now),
    )
    db.execute(
        "INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'owner', ?)",
        (hid, owner_id, now),
    )
    share_every_card(db, hid)
    return hid


def hand_over(db: sqlite3.Connection, household_id: str, new_owner_id: str) -> None:
    """Make an existing adult member the owner; the previous owner becomes a parent."""
    target = role_in(db, new_owner_id, household_id)
    if target is None:
        raise HTTPException(status_code=404, detail="Not a member of this family")
    if target == "kid":
        raise HTTPException(status_code=400, detail="A child cannot own a family")
    if target == "owner":
        raise HTTPException(status_code=400, detail="Already the owner")
    db.execute("UPDATE household_members SET role = 'parent' WHERE household_id = ? AND role = 'owner'", (household_id,))
    db.execute(
        "UPDATE household_members SET role = 'owner' WHERE household_id = ? AND user_id = ?", (household_id, new_owner_id)
    )
    db.execute("UPDATE households SET owner_id = ? WHERE id = ?", (new_owner_id, household_id))
