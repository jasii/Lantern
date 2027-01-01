"""Whose listening it is when an adult plays something: their own, a child's, or several people's at once.

A parent often plays a book for a child on the parent's own account, in the car for example. Each adult chooses,
for each family they are in, which accounts their plays are saved to. Everything that reports listening goes through
`plays.record_listen`, which asks here, so the website, the apps, offline listening and casting all follow the choice.

Only the history and the statistics follow it. The place in each book always stays with the account that played it, and
a child's daily listening time is used up only when the adult turned that on.
"""
from __future__ import annotations

import json
import sqlite3
from typing import Any

from fastapi import HTTPException

PREF_KEY = "listening_for"
ADULT_ROLES = ("owner", "parent")


def _pref_key(household_id: str) -> str:
    return f"{PREF_KEY}:{household_id}"


def _kids(db: sqlite3.Connection, household_id: str) -> list[str]:
    rows = db.execute(
        "SELECT user_id FROM household_members WHERE household_id = ? AND role = 'kid' ORDER BY joined_at, user_id", (household_id,)
    ).fetchall()
    return [r["user_id"] for r in rows]


def get_listening_for(db: sqlite3.Connection, user_id: str, household_id: str) -> dict[str, Any]:
    """`{"me": bool, "children": [ids], "usesDailyTime": bool}`.

    Children who left the family are gone from it, and with nobody left it is the adult.
    """
    row = db.execute("SELECT value FROM user_prefs WHERE user_id = ? AND key = ?", (user_id, _pref_key(household_id))).fetchone()
    try:
        data = json.loads(row["value"]) if row else {}
    except ValueError:
        data = {}
    if not isinstance(data, dict):
        data = {}
    picked = data.get("children")
    children = [k for k in _kids(db, household_id) if k in picked] if isinstance(picked, list) and picked else []
    return {"me": data.get("me") is not False or not children, "children": children, "usesDailyTime": data.get("usesDailyTime") is True}


def set_listening_for(
    db: sqlite3.Connection, user_id: str, household_id: str, me: bool, children: list[str], uses_daily_time: bool = False
) -> dict[str, Any]:
    """Store the choice: 400 when nobody is picked, 404 for anyone who is not a child of this family."""
    if not me and not children:
        raise HTTPException(status_code=400, detail="Pick at least one person")
    if set(children) - set(_kids(db, household_id)):
        raise HTTPException(status_code=404, detail="Child not found")
    value = json.dumps({"me": me, "children": sorted(set(children)), "usesDailyTime": uses_daily_time}, separators=(",", ":"))
    db.execute(
        "INSERT INTO user_prefs (user_id, key, value) VALUES (?, ?, ?) ON CONFLICT(user_id, key) DO UPDATE SET value = excluded.value",
        (user_id, _pref_key(household_id), value),
    )
    return get_listening_for(db, user_id, household_id)


def listeners(db: sqlite3.Connection, user: dict[str, Any]) -> dict[str, bool]:
    """The accounts a play by `user` is saved to, and whether it uses up each one's daily listening time.

    A child's own listening is always only theirs, and always uses it up.
    """
    household_id = user.get("household_id")
    if not household_id or user.get("household_role") not in ADULT_ROLES:
        return {user["id"]: True}
    choice = get_listening_for(db, user["id"], household_id)
    return {**({user["id"]: True} if choice["me"] else {}), **dict.fromkeys(choice["children"], choice["usesDailyTime"])}
