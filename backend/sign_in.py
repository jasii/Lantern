"""Finding the account behind a typed sign-in name, now that different families may share names.

Used by the web sign-in (`routes_auth.py`) and the Audiobookshelf-style app sign-in (`routes_abs.py`).

The typed name may be followed by the family: either in the separate `family` field, or as "Name@Family".
Names may contain "@" themselves, so the text is tried both whole and split at its last "@".
Which account is meant is decided by the password: every candidate's password is checked, and only when
more than one account accepts it is the person asked which family they mean.

Capital letters don't matter. Two families may still have an "Emma" and an "emma"; when the same password opens both,
the one spelled exactly as typed is meant (see `closest`).
"""
from __future__ import annotations

import sqlite3
from dataclasses import dataclass
from typing import Any

from .db import check_password
from .households import is_child_account, memberships, resolve_active

# Far more families sharing one name than this is not a real household; it bounds the password hashing per attempt.
MAX_CANDIDATES = 20

FAMILY_REQUIRED = {"code": "family_required", "message": "Enter your family name too."}
FAMILY_AMBIGUOUS = {"code": "family_ambiguous", "message": "Ask your server admin for help signing in."}
ABS_FAMILY_REQUIRED = "Sign in as Name@Family"


@dataclass
class Candidate:
    user: sqlite3.Row
    household_id: str | None
    household_role: str | None
    mine: list[dict[str, Any]]
    child: bool
    # Spelled exactly as typed, capital letters included.
    exact: bool = False


def _variants(typed: str, family: str | None) -> list[tuple[str, str | None]]:
    """(name, family) readings of what was typed. The whole text first, then split at the last "@"."""
    text = typed.strip()
    fam = (family or "").strip() or None
    out: list[tuple[str, str | None]] = [(text, fam)]
    if "@" in text:
        cut = text.rindex("@")
        name, after = text[:cut].strip(), text[cut + 1 :].strip()
        if name and after:
            out.append((name, after))
    return out


def find_candidates(db: sqlite3.Connection, typed: str, family: str | None = None) -> list[Candidate]:
    """Active accounts the typed name could mean, with their family roles. Nothing is checked against a password yet."""
    seen: dict[str, sqlite3.Row] = {}
    exact: set[str] = set()
    for name, fam in _variants(typed, family):
        if not name:
            continue
        if fam is None:
            rows = db.execute(
                "SELECT id, username, password_hash, abs_password_hash, role, max_volume, is_active, is_server_admin "
                "FROM users WHERE username = ? COLLATE NOCASE AND is_active = 1 ORDER BY rowid",
                (name,),
            ).fetchall()
        else:
            rows = db.execute(
                "SELECT u.id, u.username, u.password_hash, u.abs_password_hash, u.role, u.max_volume, u.is_active, u.is_server_admin "
                "FROM users u WHERE u.username = ? COLLATE NOCASE AND u.is_active = 1 AND EXISTS ("
                "  SELECT 1 FROM household_members m JOIN households h ON h.id = m.household_id "
                "  WHERE m.user_id = u.id AND h.name = ? COLLATE NOCASE) ORDER BY u.rowid",
                (name, fam),
            ).fetchall()
        for r in rows:
            seen.setdefault(r["id"], r)
            if r["username"] == name:
                exact.add(r["id"])
    out = []
    # Exact spellings first, so other people's names never push them past the limit.
    for row in sorted(seen.values(), key=lambda r: r["id"] not in exact)[:MAX_CANDIDATES]:
        household_id, household_role = resolve_active(db, row["id"], None)
        mine = memberships(db, row["id"])
        child = is_child_account(household_role, mine, row["role"], bool(row["is_server_admin"]))
        out.append(Candidate(row, household_id, household_role, mine, child, row["id"] in exact))
    return out


def matching(candidates: list[Candidate], password: str, *, app_password_for_children: bool) -> list[Candidate]:
    """The candidates whose password this is. Always does at least one hash check, so timing doesn't tell
    "no such name" from "wrong password". `app_password_for_children`: a child signs in with the app password."""
    if not candidates:
        check_password(password, None)
        return []
    out = []
    for c in candidates:
        stored = c.user["abs_password_hash"] if (c.child and app_password_for_children) else c.user["password_hash"]
        if check_password(password, stored):
            out.append(c)
    return out


def closest(accepted: list[Candidate]) -> list[Candidate]:
    """Of the accounts that accepted the password, those spelled exactly as typed; all of them when none is."""
    return [c for c in accepted if c.exact] or accepted
