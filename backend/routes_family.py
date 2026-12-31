"""Home devices: a shared tablet, phone, TV or browser that opens on a "Who's listening?" screen.

A home device belongs to one household. An adult of that household makes it (the apps do this when
an adult signs in; the website does it after a password sign-in, unless turned off there). The device then holds a long-lived
token (a cookie, or the X-Lantern-Family header for the app) that can only list and switch to
members of its own household. Entering a profile asks for its PIN (adults always, a child if set).
"""
from __future__ import annotations

import hashlib
import secrets
import time
import uuid
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, Response, status
from pydantic import BaseModel, Field

from .auth import (
    _remember_session,
    create_access_token,
    create_refresh_token,
    decode_access_token,
    end_playback_sessions,
    get_optional_user,
    is_https,
    require_admin,
    require_owner,
    require_session_admin,
    require_session_household_adult,
    require_session_owner,
    session_key,
    get_client_ip,
    sign_out,
)
from .avatar_photos import avatar_path, family_avatar_url
from .clients import identify_client
from .config import AUTH_COOKIE_NAME, FAMILY_COOKIE_NAME
from .db import get_db, log_activity, verify_secret
from .home_devices import set_device_lock, tie_session, tied_devices
from .player_layout import get_layout
from .households import ADULT_ROLES, household_adults, legacy_role, role_in
from .ratelimit import ScopedPinAttempt

router = APIRouter(prefix="/api/auth", tags=["family"])

FAMILY_MAX_AGE = 2 * 365 * 24 * 3600


# A browser that signed in with a password this recently may turn on profiles without the PIN.
FRESH_SESSION_SECONDS = 10 * 60


class FamilyDeviceRequest(BaseModel):
    # Optional right after a password sign-in (see FRESH_SESSION_SECONDS); always checked when sent.
    pin: str | None = Field(default=None, max_length=1024)
    name: str = Field(default="Family device", max_length=200)
    # "app" asks for the device token in the body, for clients that cannot keep cookies.
    client: str | None = Field(default=None, max_length=50)


class SwitchRequest(BaseModel):
    user_id: str = Field(max_length=100)
    pin: str | None = Field(default=None, max_length=1024)


class SwitchParentRequest(BaseModel):
    pin: str = Field(max_length=1024)


def _is_https(request: Request) -> bool:
    return is_https(request)


def _hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def _cleared_cookie_header() -> dict[str, str]:
    blank = Response()
    blank.delete_cookie(FAMILY_COOKIE_NAME)
    return {"set-cookie": blank.headers["set-cookie"]}


FAMILY_HEADER_NAME = "x-lantern-family"


def _request_token(request: Request) -> str | None:
    """The family token: the cookie, or the X-Lantern-Family header when there is no cookie."""
    token = request.cookies.get(FAMILY_COOKIE_NAME) or request.headers.get(FAMILY_HEADER_NAME)
    token = (token or "").strip()
    return token or None


def _find_device(request: Request) -> dict[str, Any] | None:
    token = _request_token(request)
    if not token:
        return None
    with get_db() as db:
        # A device whose household is gone is no longer a device.
        row = db.execute(
            "SELECT d.id, d.name, d.household_id, d.locked_at FROM family_devices d JOIN households h ON h.id = d.household_id "
            "WHERE d.token_hash = ?",
            (_hash(token),),
        ).fetchone()
        if row:
            db.execute("UPDATE family_devices SET last_used_at = ? WHERE id = ?", (time.time(), row["id"]))
    return dict(row) if row else None


def require_family_device(request: Request) -> dict[str, Any]:
    """A valid family-device cookie, or 401 and the cookie cleared."""
    device = _find_device(request)
    if not device:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="This device is no longer a family device",
            headers=_cleared_cookie_header(),
        )
    return device


def _start_session(
    request: Request, response: Response, user: dict[str, Any], device_id: str, household_id: str, role: str
) -> tuple[str, str]:
    """Start a session for a profile; returns the access token and a refresh token that shares its session id."""
    # The session being replaced ends, so the previous person can't be reached by going back.
    old = request.cookies.get(AUTH_COOKIE_NAME)
    if old:
        sign_out(old.strip())
    token = create_access_token(user["id"], user["username"], role, household_id=household_id)
    payload = decode_access_token(token)
    refresh = create_refresh_token(user["id"], user["username"], role, payload["sid"] if payload else None, household_id)
    if payload:
        # Remembered so removing the device can end every session it started.
        tie_session(device_id, session_key(token, payload), own=False)
    response.set_cookie(
        key=AUTH_COOKIE_NAME,
        value=token,
        httponly=True,
        samesite="lax",
        secure=_is_https(request),
        max_age=30 * 24 * 3600,
    )
    return token, refresh


def _session_body(token: str, user: Any, role: str, refresh: str | None = None) -> dict[str, Any]:
    with get_db() as db:
        layout = get_layout(db, user["id"])
    return {
        "token": token,
        "refreshToken": refresh,
        "user": {
            "id": user["id"],
            "username": user["username"],
            "role": role,
            "maxVolume": user["max_volume"],
            "playerLayout": layout,
        },
    }


def create_home_device(db: Any, household_id: str, created_by: str, name: str | None) -> tuple[str, str, str]:
    """Add a home device for a household. Returns (id, raw token, name); only the token's hash is stored."""
    raw = secrets.token_urlsafe(32)
    clean = (name or "").strip()[:60] or "Family device"
    device_id = f"fam-{uuid.uuid4().hex[:12]}"
    db.execute(
        "INSERT INTO family_devices (id, token_hash, name, created_by, created_at, household_id) VALUES (?, ?, ?, ?, ?, ?)",
        (device_id, _hash(raw), clean, created_by, time.time(), household_id),
    )
    return device_id, raw, clean


def adult_signed_in_here(request: Request, household_id: str | None, key: str) -> None:
    """An adult signed in (or picked this family) on a home device of the family: the sign-in goes when the device
    does, and it lifts the parent lock."""
    device = _find_device(request)
    if device and device["household_id"] == household_id:
        tie_session(device["id"], key, own=True)
        set_device_lock([device["id"]], False)


def app_device_for_login(
    request: Request, user: dict[str, Any], household_id: str, name: str | None, key: str
) -> dict[str, Any]:
    """The home device an app gets when an adult signs in to a household. The sign-in `key` is tied to it.

    If the request already carries a valid device token for that household nothing is created (the app
    keeps its token, which is not stored in plain and so can't be returned again); a token for another
    household is replaced by a new device. A sign-in that already has a device in the household, but did not
    send its token, gets a new token for that same device. Returns `{"device": {...}, "deviceToken": raw}`,
    with no `deviceToken` when the existing one is kept.
    """
    existing = _find_device(request)
    if existing and existing["household_id"] == household_id:
        adult_signed_in_here(request, household_id, key)
        return {"device": {"id": existing["id"], "name": existing["name"], "householdId": household_id, "created": False}}
    mine = next((d for d in tied_devices(key) if d["household_id"] == household_id), None)
    if mine:
        raw = secrets.token_urlsafe(32)
        with get_db() as db:
            db.execute("UPDATE family_devices SET token_hash = ?, locked_at = NULL WHERE id = ?", (_hash(raw), mine["id"]))
        tie_session(mine["id"], key, own=True)
        return {
            "device": {"id": mine["id"], "name": mine["name"], "householdId": household_id, "created": False},
            "deviceToken": raw,
        }
    with get_db() as db:
        device_id, raw, clean = create_home_device(db, household_id, user["id"], name)
    tie_session(device_id, key, own=True)
    log_activity("family_device_added", user_id=user["id"], username=user["username"], client_name=identify_client(request)[0], ip_address=get_client_ip(request))
    return {
        "device": {"id": device_id, "name": clean, "householdId": household_id, "created": True},
        "deviceToken": raw,
    }


def _session_is_fresh(user: dict[str, Any]) -> bool:
    iat = user.get("session_iat")
    return bool(iat) and time.time() - float(iat) <= FRESH_SESSION_SECONDS


def may_make_app_device(request: Request, user: dict[str, Any]) -> bool:
    """Whether an app may become a home device just by picking a family: right after a sign-in, or on a device that is
    one already. Otherwise an old sign-in could put a device back after it was removed."""
    return _session_is_fresh(user) or bool(tied_devices(user.get("session_key"))) or _find_device(request) is not None


@router.post("/family-device")
def make_family_device(
    body: FamilyDeviceRequest,
    request: Request,
    response: Response,
    adult: dict[str, Any] = Depends(require_session_household_adult),
):
    """Turn on profiles for this browser (or an app) for the adult's active household.

    The PIN is only required when the session is older than 10 minutes, so an adult who has just
    typed their password isn't asked again; a PIN that is sent is always checked.
    """
    if body.pin is not None or not _session_is_fresh(adult):
        attempt = ScopedPinAttempt(user_id=adult["id"])
        if not body.pin or not verify_secret(body.pin, adult.get("parent_pin_hash")):
            raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Incorrect Parent PIN")
        attempt.succeeded()

    with get_db() as db:
        device_id, raw, name = create_home_device(db, adult["household_id"], adult["id"], body.name)
    # Removing the device ends this sign-in too, on whoever's phone it is by then.
    tie_session(device_id, adult["session_key"], own=True)
    response.set_cookie(
        key=FAMILY_COOKIE_NAME,
        value=raw,
        httponly=True,
        samesite="lax",
        secure=_is_https(request),
        max_age=FAMILY_MAX_AGE,
    )
    log_activity("family_device_added", user_id=adult["id"], username=adult["username"], client_name=identify_client(request)[0], ip_address=get_client_ip(request))
    body_out: dict[str, Any] = {"id": device_id, "name": name, "householdId": adult["household_id"]}
    if body.client == "app":
        body_out["deviceToken"] = raw
    return body_out


@router.delete("/family-device")
def forget_this_device(
    request: Request, response: Response, adult: dict[str, Any] = Depends(require_session_household_adult)
):
    """Any adult of the household can stop this browser or app from being a home device.

    They stay signed in when they used their password; a profile entered from the picker ends with the device.
    """
    device = _find_device(request)
    if not device or device["household_id"] != adult["household_id"]:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="This is not a home device")
    _revoke(device["id"], adult["household_id"], keep=adult.get("session_key"))
    for name, value in _cleared_cookie_header().items():
        response.headers[name] = value
    return {"ok": True}


@router.get("/family-device/status")
def family_status(request: Request, response: Response):
    if not _request_token(request):
        return {"enabled": False}
    if _find_device(request):
        return {"enabled": True}
    if request.cookies.get(FAMILY_COOKIE_NAME):
        response.delete_cookie(FAMILY_COOKIE_NAME)
    return {"enabled": False}


def household_profiles(household_id: str, kids_only: bool = False) -> list[dict[str, Any]]:
    """Active members: adults first, then children, each by name."""
    with get_db() as db:
        rows = db.execute(
            """
            SELECT u.id, u.username, m.role, u.avatar, u.color, (u.parent_pin_hash IS NOT NULL) AS has_pin
            FROM household_members m JOIN users u ON u.id = m.user_id
            WHERE m.household_id = ? AND u.is_active = 1
            ORDER BY (m.role = 'kid'), u.username COLLATE NOCASE, u.id
            """,
            (household_id,),
        ).fetchall()
    return [
        {
            "id": r["id"],
            "username": r["username"],
            "role": r["role"],
            "avatar": r["avatar"],
            "color": r["color"],
            "avatarUrl": family_avatar_url(r["id"]),
            "hasPin": bool(r["has_pin"]),
        }
        for r in rows
        if not kids_only or r["role"] == "kid"
    ]


@router.get("/profiles")
def list_profiles(device: dict[str, Any] = Depends(require_family_device)):
    """Who's listening: the device's household, nobody else."""
    return {"profiles": household_profiles(device["household_id"])}


@router.get("/family-device/avatars/{user_id}")
def family_avatar(user_id: str, device: dict[str, Any] = Depends(require_family_device)):
    """A profile photo for the picker: only people of the device's own household."""
    path = avatar_path(user_id)
    with get_db() as db:
        member = db.execute(
            "SELECT 1 FROM household_members WHERE household_id = ? AND user_id = ?", (device["household_id"], user_id)
        ).fetchone()
    if path is None or not member:
        raise HTTPException(status_code=404, detail="Not found")
    try:
        stat = path.stat()
        data = path.read_bytes()
    except OSError:
        raise HTTPException(status_code=404, detail="Not found") from None
    headers = {"Cache-Control": "private, max-age=3600", "ETag": f'"{int(stat.st_mtime)}-{stat.st_size}"', "X-Content-Type-Options": "nosniff"}
    return Response(data, media_type="image/webp", headers=headers)


@router.get("/family-device/kids")
def family_kids(device: dict[str, Any] = Depends(require_family_device)):
    kids = household_profiles(device["household_id"], kids_only=True)
    return {"kids": [{"id": k["id"], "username": k["username"], "avatar": k["avatar"], "color": k["color"], "avatarUrl": k["avatarUrl"]} for k in kids]}


@router.post("/switch")
def switch_profile(
    body: SwitchRequest,
    request: Request,
    response: Response,
    device: dict[str, Any] = Depends(require_family_device),
):
    """Enter a profile of the device's household; its PIN is needed when it has one (adults always)."""
    current = get_optional_user(request)
    if current and current.get("locked"):
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Parent lock is on")
    household_id = device["household_id"]
    with get_db() as db:
        role = role_in(db, body.user_id, household_id)
        target = db.execute(
            "SELECT id, username, role, max_volume, parent_pin_hash, is_server_admin FROM users WHERE id = ? AND is_active = 1",
            (body.user_id,),
        ).fetchone()
    if not role or not target:
        # Same answer for "no such person" and "in another household".
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Profile not found")
    if device["locked_at"] and role not in ADULT_ROLES:
        # Locked by a parent on this device, whatever session it had: only an adult's own PIN gets past it.
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Parent lock is on")
    if target["parent_pin_hash"]:
        if not body.pin:
            raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="PIN required")
        attempt = ScopedPinAttempt(user_id=target["id"], device_id=device["id"])
        if not verify_secret(body.pin, target["parent_pin_hash"]):
            raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Incorrect PIN")
        attempt.succeeded()
    elif role in ADULT_ROLES:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Set a PIN for this profile first")
    if device["locked_at"]:
        set_device_lock([device["id"]], False)
    session_role = legacy_role(bool(target["is_server_admin"]) or target["role"] == "admin", role, target["role"])
    token, refresh = _start_session(request, response, target, device["id"], household_id, session_role)
    log_activity("family_switch", user_id=target["id"], username=target["username"], client_name=identify_client(request)[0], ip_address=get_client_ip(request))
    return _session_body(token, target, session_role, refresh)


@router.post("/switch-parent")
def switch_to_parent(
    body: SwitchParentRequest,
    request: Request,
    response: Response,
    device: dict[str, Any] = Depends(require_family_device),
):
    """Kept for older clients: the PIN of any adult in the device's household picks that adult."""
    household_id = device["household_id"]
    attempt = ScopedPinAttempt(device_id=device["id"], household_id=household_id)
    with get_db() as db:
        adults = household_adults(db, household_id)
        match = next((a for a in adults if a["parent_pin_hash"] and verify_secret(body.pin, a["parent_pin_hash"])), None)
        full = (
            db.execute(
                "SELECT id, username, role, max_volume, is_server_admin FROM users WHERE id = ?", (match["id"],)
            ).fetchone()
            if match
            else None
        )
        role = role_in(db, match["id"], household_id) if match else None
    if not match or not full:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Incorrect Parent PIN")
    attempt.succeeded()
    if device["locked_at"]:
        set_device_lock([device["id"]], False)
    session_role = legacy_role(bool(full["is_server_admin"]) or full["role"] == "admin", role, full["role"])
    token, refresh = _start_session(request, response, full, device["id"], household_id, session_role)
    log_activity("family_switch_parent", user_id=full["id"], username=full["username"], client_name=identify_client(request)[0], ip_address=get_client_ip(request))
    return _session_body(token, full, session_role, refresh)


def _device_rows(db: Any, household_id: str | None) -> list[Any]:
    where, params = ("WHERE d.household_id = ?", (household_id,)) if household_id else ("", ())
    return db.execute(
        f"""
        SELECT d.id, d.name, d.created_at, d.last_used_at, u.username AS created_by, d.token_hash,
               d.household_id, h.name AS household_name
        FROM family_devices d
        LEFT JOIN users u ON u.id = d.created_by
        LEFT JOIN households h ON h.id = d.household_id
        {where}
        ORDER BY d.created_at DESC
        """,
        params,
    ).fetchall()


def _device_list(request: Request, household_id: str | None) -> dict[str, Any]:
    current = _request_token(request)
    current_hash = _hash(current) if current else None
    with get_db() as db:
        rows = _device_rows(db, household_id)
    return {
        "devices": [
            {
                "id": r["id"],
                "name": r["name"],
                "created_at": r["created_at"],
                "last_used_at": r["last_used_at"],
                "created_by": r["created_by"],
                "household_id": r["household_id"],
                "household_name": r["household_name"],
                "current": r["token_hash"] == current_hash,
            }
            for r in rows
        ]
    }


def _revoke(device_id: str, household_id: str | None, keep: str | None = None) -> bool:
    """Remove a device (of one household, or any when household_id is None) and end its sessions.

    `keep` is the session of the person asking: a password sign-in carries on when it removes its own device.
    """
    with get_db() as db:
        row = db.execute(
            "SELECT id FROM family_devices WHERE id = ?" + (" AND household_id = ?" if household_id else ""),
            (device_id, household_id) if household_id else (device_id,),
        ).fetchone()
        if not row:
            return False
        ties = db.execute("SELECT key, own FROM family_device_sessions WHERE device_id = ?", (device_id,)).fetchall()
        db.execute("DELETE FROM family_device_sessions WHERE device_id = ?", (device_id,))
        db.execute("DELETE FROM family_devices WHERE id = ?", (device_id,))
    keys = [t["key"] for t in ties if not (t["own"] and t["key"] == keep)]
    for key in keys:
        _remember_session("revoked_sessions", key)
    # Their open playback sessions go too, so a track link they already hold stops working.
    end_playback_sessions(sign_in_keys=keys)
    return True


def revoke_user_devices(user_id: str, household_id: str | None = None) -> int:
    """Remove the home devices a person set up, in one family or (None) in every family, and end their sessions.

    Used when the person leaves a family, is deactivated or is deleted: a tablet they set up must not keep working.
    Devices they set up in other families stay when one family is given.
    """
    with get_db() as db:
        rows = db.execute(
            "SELECT id, household_id FROM family_devices WHERE created_by = ?" + (" AND household_id = ?" if household_id else ""),
            (user_id, household_id) if household_id else (user_id,),
        ).fetchall()
    return sum(1 for r in rows if _revoke(r["id"], r["household_id"]))


def revoke_household_devices(household_id: str) -> None:
    """Remove every home device of a family and end their sessions (the family is going away)."""
    with get_db() as db:
        ids = [r["id"] for r in db.execute("SELECT id FROM family_devices WHERE household_id = ?", (household_id,))]
    for device_id in ids:
        _revoke(device_id, household_id)


def lock_devices(request: Request, user: dict[str, Any], locked: bool) -> None:
    """Keep the parent lock on the device as well as on the session: the one asking, and any this session belongs to."""
    if not user.get("session_key"):
        return
    here = _find_device(request)
    ids = {d["id"] for d in tied_devices(user["session_key"])} | ({here["id"]} if here else set())
    set_device_lock(sorted(ids), locked)


@router.get("/family-devices")
def list_family_devices(request: Request, _admin: dict[str, Any] = Depends(require_admin)):
    """Server admin: every household's devices."""
    return _device_list(request, None)


@router.delete("/family-devices/{device_id}")
def revoke_family_device(device_id: str, admin: dict[str, Any] = Depends(require_session_admin)):
    _revoke(device_id, None, keep=admin.get("session_key"))
    return {"ok": True}


household_router = APIRouter(prefix="/api/household", tags=["family"])


@household_router.get("/devices")
def household_devices(request: Request, owner: dict[str, Any] = Depends(require_owner)):
    """The owner sees the home devices of their household."""
    return _device_list(request, owner["household_id"])


@household_router.delete("/devices/{device_id}")
def revoke_household_device(device_id: str, owner: dict[str, Any] = Depends(require_session_owner)):
    if not _revoke(device_id, owner["household_id"], keep=owner.get("session_key")):
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Device not found")
    return {"ok": True}
