"""A household's children: their rules, curated shelf and story lock.

Adults (owner or parent) of the child's household manage them; another household's child is "not found". The server
admin manages every child, from the account pages in Admin.
Everything the rules change is enforced in `parental.py` wherever a child lists or streams books.
"""
from __future__ import annotations

import time
from typing import Any

from fastapi import APIRouter, Body, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field

from . import ages, recap
from .archives import build_library
from .avatar_photos import avatar_url
from .auth import refuse_token, require_household_adult, require_member, require_unlocked
from .db import get_db, hash_secret
from .cast import CAST_MODES, child_device_ids, get_mode, list_devices, set_child_cast
from .households import clean_password, clean_pin, role_in
from .offline import OFFLINE_MODES, get_offline, set_offline_cards
from .listening_for import set_listening_for
from .player_layout import get_layout, set_layout
from .parental import add_to_shelf, get_rules, get_shelf, remove_from_shelf, set_shelf
from .sharing import household_cards
from .routes_streams import clean_look, clean_rules

router = APIRouter(prefix="/api/household/children", tags=["children"])
me_router = APIRouter(prefix="/api/me", tags=["children"])


class RulesRequest(BaseModel):
    """Every field is optional: only the ones sent change. `pin` is a string to set, null to remove."""

    model_config = ConfigDict(populate_by_name=True)

    pin: Any = None
    daily_limit_minutes: int | None = Field(default=None, alias="dailyLimitMinutes")
    quiet_start: str | None = Field(default=None, alias="quietStart")
    quiet_end: str | None = Field(default=None, alias="quietEnd")
    require_approval: bool | None = Field(default=None, alias="requireApproval")
    story_lock: bool | None = Field(default=None, alias="storyLock")
    story_lock_slug: str | None = Field(default=None, alias="storyLockSlug")
    curated: bool | None = None
    birthday: Any = None  # "YYYY-MM-DD"; null or "" removes it
    age_filter: bool | None = Field(default=None, alias="ageFilter")
    avatar: str | None = None
    color: str | None = None
    offline: str | None = None
    offline_cards: list[str] | None = Field(default=None, alias="offlineCards")
    cast_mode: str | None = Field(default=None, alias="castMode")
    cast_devices: list[str] | None = Field(default=None, alias="castDevices")
    recap: bool | None = None


class ListeningForRequest(BaseModel):
    me: bool
    children: list[str] = Field(default_factory=list, max_length=100)
    # Whether playing for a child uses up the child's daily listening time.
    usesDailyTime: bool = False


class AppPasswordRequest(BaseModel):
    password: str


class ShelfRequest(BaseModel):
    slugs: list[str]


class AddRequest(BaseModel):
    slug: str


def _library_slugs(household_id: str | None = None) -> set[str]:
    """Books that exist and are shared with the household (all of them when no household is given)."""
    with get_db() as db:
        return {c["slug"] for c in household_cards(db, household_id, build_library())}


def managed_child(child_id: str, user: dict[str, Any] = Depends(require_unlocked)) -> dict[str, Any]:
    """The signed-in adult who may manage the child in the path, or 404.

    An adult manages the children of their active household. The server admin manages every child, signed in and not
    with an API token; their `household_id` is then the child's, so what is shared with that family is what counts.
    """
    with get_db() as db:
        if user.get("server_admin") and not user.get("via_token"):
            row = db.execute("SELECT household_id FROM household_members WHERE user_id = ? AND role = 'kid'", (child_id,)).fetchone()
            if row:
                return {**user, "household_id": row["household_id"]}
        else:
            require_household_adult(require_member(user))
            if role_in(db, child_id, user["household_id"]) == "kid":
                return user
    raise HTTPException(status_code=404, detail="Child not found")


def session_managed_child(adult: dict[str, Any] = Depends(managed_child)) -> dict[str, Any]:
    return refuse_token(adult)


MAX_CHILD_YEARS = 25


def _clean_birthday(value: Any) -> str | None:
    """The birthday to store: a date, not in the future and not more than 25 years ago; null or "" removes it."""
    if value is None or (isinstance(value, str) and not value.strip()):
        return None
    born = ages.parse_birthday(value.strip()) if isinstance(value, str) else None
    if not born:
        raise HTTPException(status_code=400, detail="Birthday must be a date like 2019-05-31")
    today = ages.today()
    if born > today:
        raise HTTPException(status_code=400, detail="Birthday can't be in the future")
    if (born.year, born.month, born.day) < (today.year - MAX_CHILD_YEARS, today.month, today.day):
        raise HTTPException(status_code=400, detail=f"Birthday can't be more than {MAX_CHILD_YEARS} years ago")
    return born.isoformat()


def _rules_out(child_id: str, with_birthday: bool = False) -> dict[str, Any]:
    """The child's rules. The birthday is only in the answers of GET and PUT .../rules."""
    with get_db() as db:
        rules = get_rules(db, child_id)
        offline_mode, offline_picked = get_offline(db, child_id)
        cast_mode, cast_devices = get_mode(db, child_id), child_device_ids(db, child_id)
        recap_on = recap.get_prefs(db, child_id)["recap_enabled"] != "0"
        row = db.execute("SELECT avatar, color, (parent_pin_hash IS NOT NULL) AS has_pin, (abs_password_hash IS NOT NULL) AS has_app FROM users WHERE id = ?", (child_id,)).fetchone()
    out = {
        "pin": bool(row["has_pin"]),
        "hasAppPassword": bool(row["has_app"]),
        "dailyLimitMinutes": rules["daily_limit_minutes"],
        "quietStart": rules["quiet_start"],
        "quietEnd": rules["quiet_end"],
        "requireApproval": bool(rules["require_approval"]),
        "storyLock": bool(rules["story_lock"]),
        "storyLockSlug": rules["story_lock_slug"],
        "curated": bool(rules["curated"]),
        "ageFilter": bool(rules["age_filter"]),
        "avatar": row["avatar"],
        "color": row["color"],
        "avatarUrl": avatar_url(child_id),
        "offline": offline_mode,
        "offlineCards": offline_picked,
        "castMode": cast_mode,
        "castDevices": cast_devices,
        "recap": recap_on,
        # False while the server admin has the Recap off or the AI isn't set up: the choice then does nothing.
        "recapAvailable": recap.is_available(child_id),
    }
    if with_birthday:
        out["birthday"] = rules["birthday"]
    return out


@router.post("/me/shelf")
def add_to_own_shelf(body: AddRequest, user: dict[str, Any] = Depends(require_member)):
    """On a child's session a parent has just unlocked: put a book on the child's own shelf (at the end)."""
    if user.get("household_role") != "kid" or not user.get("parent_unlocked"):
        raise HTTPException(status_code=403, detail="A parent has to unlock this profile first")
    if body.slug not in _library_slugs(user["household_id"]):
        raise HTTPException(status_code=404, detail="Card not found")
    with get_db() as db:
        return {"slugs": add_to_shelf(db, user["id"], body.slug)}


@router.get("/curated-shelves")
def get_curated_shelves(adult: dict[str, Any] = Depends(require_household_adult)):
    """The children whose books a grown-up picks by hand, with their shelves, in the household's member order."""
    with get_db() as db:
        rows = db.execute(
            """
            SELECT u.id, u.username, u.avatar, u.color, s.card_slug
            FROM household_members m JOIN users u ON u.id = m.user_id
            LEFT JOIN child_shelf s ON s.child_id = u.id
            WHERE m.household_id = ? AND m.role = 'kid' AND u.curated = 1
            ORDER BY u.username COLLATE NOCASE, u.id, s.position, s.card_slug
            """,
            (adult["household_id"],),
        ).fetchall()
    children: dict[str, dict[str, Any]] = {}
    for r in rows:
        child = children.get(r["id"])
        if child is None:
            child = children[r["id"]] = {
                "id": r["id"],
                "username": r["username"],
                "avatar": r["avatar"],
                "color": r["color"],
                "avatarUrl": avatar_url(r["id"]),
                "slugs": [],
            }
        if r["card_slug"] is not None:
            child["slugs"].append(r["card_slug"])
    return {"children": list(children.values())}


@router.get("/{child_id}/rules")
def get_child_rules(child_id: str, adult: dict[str, Any] = Depends(managed_child)):
    return _rules_out(child_id, with_birthday=True)


@router.put("/{child_id}/rules")
def put_child_rules(child_id: str, body: RulesRequest, adult: dict[str, Any] = Depends(managed_child)):
    sent = body.model_fields_set
    updates: list[str] = []
    params: list[Any] = []

    quiet = clean_rules(body)  # type: ignore[arg-type]  (same field names as the admin request)
    with get_db() as db:
        current = get_rules(db, child_id)
    start = quiet.get("quiet_start", current["quiet_start"])
    end = quiet.get("quiet_end", current["quiet_end"])
    if bool(start) != bool(end):
        raise HTTPException(status_code=400, detail="Set both a start and an end for quiet hours, or neither")
    for key, value in quiet.items():
        updates.append(f"{key} = ?")
        params.append(value)

    if "pin" in sent and not isinstance(body.pin, bool):
        # A string sets the PIN, null removes it; a boolean (the GET shape sent back) leaves it alone.
        if body.pin is None:
            updates.append("parent_pin_hash = NULL")
        elif isinstance(body.pin, str):
            updates.append("parent_pin_hash = ?")
            params.append(hash_secret(clean_pin(body.pin)))
        else:
            raise HTTPException(status_code=400, detail="PIN must be 4 to 8 digits")

    if body.require_approval is not None:
        updates.append("require_approval = ?")
        params.append(1 if body.require_approval else 0)
        if body.require_approval and not current["require_approval"]:
            # Cards already in the library stay visible; only newer ones need approval.
            updates.append("approval_since = ?")
            params.append(time.time())
        elif not body.require_approval:
            updates.append("approval_since = NULL")

    if body.curated is not None:
        updates.append("curated = ?")
        params.append(1 if body.curated else 0)

    birthday = current["birthday"]
    if "birthday" in sent:
        birthday = _clean_birthday(body.birthday)
        updates.append("birthday = ?")
        params.append(birthday)
    if body.age_filter and not birthday:
        raise HTTPException(status_code=400, detail="Add a birthday to only show books for their age")
    if "birthday" in sent and not birthday:
        # The filter can't work without a birthday.
        updates.append("age_filter = 0")
    elif body.age_filter is not None:
        updates.append("age_filter = ?")
        params.append(1 if body.age_filter else 0)

    lock = body.story_lock if body.story_lock is not None else bool(current["story_lock"])
    slug = body.story_lock_slug if "story_lock_slug" in sent else current["story_lock_slug"]
    if body.story_lock is not None or "story_lock_slug" in sent:
        if lock and not slug:
            raise HTTPException(status_code=400, detail="Pick the audiobook to lock to")
        if slug and slug not in _library_slugs(adult["household_id"]):
            raise HTTPException(status_code=400, detail=f"Unknown book: {slug}")
        updates.append("story_lock = ?")
        params.append(1 if lock else 0)
        updates.append("story_lock_slug = ?")
        params.append(slug if lock else None)

    if body.offline is not None:
        if body.offline not in OFFLINE_MODES:
            raise HTTPException(status_code=400, detail="Offline must be off, shelf, picked or all")
        updates.append("offline_mode = ?")
        params.append(body.offline)
    picked_slugs: list[str] | None = None
    if body.offline_cards is not None:
        known = _library_slugs(adult["household_id"])
        unknown = [s for s in body.offline_cards if s not in known]
        if unknown:
            raise HTTPException(status_code=400, detail=f"Unknown book: {unknown[0]}")
        picked_slugs = body.offline_cards

    if body.cast_mode is not None and body.cast_mode not in CAST_MODES:
        raise HTTPException(status_code=400, detail="Casting must be off, chosen or any")
    if body.cast_devices is not None:
        with get_db() as db:
            listed = {d["deviceId"] for d in list_devices(db, adult["household_id"])}
        unknown = [d for d in body.cast_devices if d not in listed]
        if unknown:
            raise HTTPException(status_code=400, detail="Unknown cast device")

    if "avatar" in sent or "color" in sent:
        avatar, color = clean_look(body.avatar, body.color)
        if "avatar" in sent:
            updates.append("avatar = ?")
            params.append(avatar)
        if "color" in sent:
            updates.append("color = ?")
            params.append(color)

    if body.recap is not None:
        with get_db() as db:
            recap.set_pref(db, child_id, "recap_enabled", "1" if body.recap else "0")

    if updates or picked_slugs is not None or body.cast_mode is not None or body.cast_devices is not None:
        with get_db() as db:
            if updates:
                db.execute(f"UPDATE users SET {', '.join(updates)} WHERE id = ?", [*params, child_id])
            if picked_slugs is not None:
                set_offline_cards(db, child_id, picked_slugs)
            if body.cast_mode is not None or body.cast_devices is not None:
                set_child_cast(db, adult["household_id"], child_id, body.cast_mode, body.cast_devices)
    return _rules_out(child_id, with_birthday=True)


@router.get("/{child_id}/player-layout")
def get_child_player_layout(child_id: str, adult: dict[str, Any] = Depends(managed_child)):
    with get_db() as db:
        return get_layout(db, child_id)


@router.put("/{child_id}/player-layout")
def put_child_player_layout(child_id: str, body: dict[str, Any] = Body(...), adult: dict[str, Any] = Depends(managed_child)):
    with get_db() as db:
        return set_layout(db, child_id, body)


@me_router.put("/player-layout")
def put_my_player_layout(body: dict[str, Any] = Body(...), adult: dict[str, Any] = Depends(require_household_adult)):
    """An adult sets their own player layout; a child's is set by a parent (403 for kids)."""
    with get_db() as db:
        return set_layout(db, adult["id"], body)


@me_router.put("/listening-for")
def put_my_listening_for(body: ListeningForRequest, adult: dict[str, Any] = Depends(require_household_adult)):
    """An adult chooses whose history and statistics their own plays count for in this family."""
    with get_db() as db:
        return set_listening_for(db, adult["id"], adult["household_id"], body.me, body.children, body.usesDailyTime)


@router.get("/{child_id}/shelf")
def get_child_shelf(child_id: str, adult: dict[str, Any] = Depends(managed_child)):
    with get_db() as db:
        return {"slugs": get_shelf(db, child_id)}


@router.put("/{child_id}/shelf")
def put_child_shelf(child_id: str, body: ShelfRequest, adult: dict[str, Any] = Depends(managed_child)):
    known = _library_slugs(adult["household_id"])
    unknown = [s for s in body.slugs if s not in known]
    if unknown:
        raise HTTPException(status_code=400, detail=f"Unknown book: {unknown[0]}")
    with get_db() as db:
        return {"slugs": set_shelf(db, child_id, body.slugs)}


@router.post("/{child_id}/shelf")
def add_to_child_shelf(child_id: str, body: AddRequest, adult: dict[str, Any] = Depends(managed_child)):
    """Put one book at the end of a child's shelf."""
    if body.slug not in _library_slugs(adult["household_id"]):
        raise HTTPException(status_code=404, detail="Card not found")
    with get_db() as db:
        return {"slugs": add_to_shelf(db, child_id, body.slug)}


@router.delete("/{child_id}/shelf/{slug}")
def remove_from_child_shelf(child_id: str, slug: str, adult: dict[str, Any] = Depends(managed_child)):
    """Take one book off a child's shelf. It need not be in the library any more."""
    with get_db() as db:
        return {"slugs": remove_from_shelf(db, child_id, slug)}


@router.post("/{child_id}/lock-current")
def lock_to_current(child_id: str, adult: dict[str, Any] = Depends(managed_child)):
    """Lock the child to the book they are playing now, or played last."""
    known = _library_slugs(adult["household_id"])
    with get_db() as db:
        rows = db.execute(
            "SELECT card_slug FROM playback_progress WHERE user_id = ? ORDER BY updated_at DESC", (child_id,)
        ).fetchall()
        slug = next((r["card_slug"] for r in rows if r["card_slug"] in known), None)
        if not slug:
            raise HTTPException(status_code=409, detail="Nothing has been played yet")
        db.execute("UPDATE users SET story_lock = 1, story_lock_slug = ? WHERE id = ?", (slug, child_id))
    return _rules_out(child_id)




def _end_app_sessions(db: Any, child_id: str) -> None:
    """Changing the app password ends the child's Audiobookshelf-app sessions. Their tokens stop working on their
    own (they carry a fingerprint of the old password); the child stays signed in on the home tablets and the web."""
    db.execute(
        "DELETE FROM active_streams WHERE user_id = ? AND session_id IN (SELECT session_id FROM abs_sessions WHERE user_id = ?)",
        (child_id, child_id),
    )
    db.execute("DELETE FROM abs_sessions WHERE user_id = ?", (child_id,))


@router.put("/{child_id}/app-password")
def put_app_password(
    child_id: str, body: AppPasswordRequest, adult: dict[str, Any] = Depends(session_managed_child)
):
    """Set the password this child uses in an Audiobookshelf app (their account password stays unusable)."""
    with get_db() as db:
        name = db.execute("SELECT username FROM users WHERE id = ?", (child_id,)).fetchone()["username"]
    hashed = hash_secret(clean_password(body.password, name, what="App password"))
    with get_db() as db:
        db.execute("UPDATE users SET abs_password_hash = ? WHERE id = ?", (hashed, child_id))
        _end_app_sessions(db, child_id)
    return _rules_out(child_id)


@router.delete("/{child_id}/app-password")
def delete_app_password(child_id: str, adult: dict[str, Any] = Depends(session_managed_child)):
    with get_db() as db:
        db.execute("UPDATE users SET abs_password_hash = NULL WHERE id = ?", (child_id,))
        _end_app_sessions(db, child_id)
    return _rules_out(child_id)
