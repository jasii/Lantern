from __future__ import annotations

import base64
import hashlib
import secrets
import sqlite3
import time
import urllib.parse
import uuid
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, Response, status
from pydantic import BaseModel, Field
from webauthn import (
    generate_authentication_options,
    generate_registration_options,
    options_to_json,
    verify_authentication_response,
    verify_registration_response,
)
from webauthn.helpers import bytes_to_base64url, base64url_to_bytes
from webauthn.helpers.structs import (
    AuthenticatorSelectionCriteria,
    PublicKeyCredentialDescriptor,
    UserVerificationRequirement,
)

from .auth import (
    add_cards_mode,
    create_access_token,
    create_refresh_token,
    end_playback_sessions,
    extract_token_from_request,
    get_client_ip,
    TOKEN_SCOPES,
    decode_access_token,
    require_session_user,
    require_unlocked,
    require_user,
    clear_parent_unlocked,
    set_parent_lock,
    set_parent_unlocked,
    set_session_cookie,
    session_key,
    sign_out,
)
from .avatar_photos import avatar_url
from .cast import get_mode
from .clients import identify_client
from .config import APP_ORIGIN, AUTH_COOKIE_NAME, RP_ID, RP_NAME
from .parental import get_rules, rest_status
from .db import check_password, get_db, hash_secret, log_activity, verify_secret
from .home_devices import carry_ties, extend_ties
from .listening_for import get_listening_for
from .player_layout import get_layout
from .households import (
    ADULT_ROLES,
    clean_pin,
    clean_username,
    clean_password,
    household_adults,
    is_child_account,
    legacy_role,
    memberships,
    resolve_active,
    begin_write,
    ensure_name_free,
    household_ids_of,
)
from .recap import get_prefs
from .ratelimit import AddressFailures, LoginAttempt, PinAttempt, ScopedPinAttempt
from .sign_in import FAMILY_AMBIGUOUS, FAMILY_REQUIRED, closest, find_candidates, matching
from .routes_family import adult_signed_in_here, app_device_for_login, lock_devices, may_make_app_device

router = APIRouter(prefix="/api/auth", tags=["auth"])

# Short-lived in-memory WebAuthn challenges: challenge_b64 -> (user_id, expires_at)
WEBAUTHN_CHALLENGES: dict[str, tuple[str, float]] = {}


def _remember_challenge(challenge: str, user_id: str) -> None:
    now = time.time()
    for key in [k for k, (_, expires) in WEBAUTHN_CHALLENGES.items() if expires < now]:
        WEBAUTHN_CHALLENGES.pop(key, None)
    WEBAUTHN_CHALLENGES[challenge] = (user_id, now + 300)


# Longest sign-in name and password accepted before anything is looked up or hashed.
MAX_USERNAME_LENGTH = 200
MAX_PASSWORD_LENGTH = 1024


class LoginRequest(BaseModel):
    username: str = Field(max_length=MAX_USERNAME_LENGTH)
    password: str = Field(max_length=MAX_PASSWORD_LENGTH)
    # Only needed when the same name is used in more than one family: the family's name (or write "Name@Family").
    family: str | None = Field(default=None, max_length=60)
    # "app" makes the signed-in adult's household a home device and returns its `deviceToken`.
    client: str | None = None
    device_name: str | None = None


class HouseholdChoice(BaseModel):
    id: str = Field(max_length=100)
    client: str | None = Field(default=None, max_length=50)
    device_name: str | None = Field(default=None, max_length=200)


class UpdateMeRequest(BaseModel):
    username: str | None = None
    current_pin: str | None = None
    new_pin: str | None = None


class PinVerifyRequest(BaseModel):
    pin: str = Field(max_length=MAX_PASSWORD_LENGTH)


class CreateTokenRequest(BaseModel):
    name: str
    # Days until it stops working; null (or left out) never expires, as before tokens could expire.
    expires_days: int | None = None
    scope: str = "full"


class ChangePasswordRequest(BaseModel):
    current_password: str = Field(max_length=MAX_PASSWORD_LENGTH)
    new_password: str = Field(max_length=MAX_PASSWORD_LENGTH)
    # "app" asks for the new access and refresh tokens in the body, for clients that cannot keep cookies.
    client: str | None = None


class WebAuthnFinishRegRequest(BaseModel):
    credential: dict[str, Any]
    device_name: str = "Browser Biometric"


class WebAuthnFinishAuthRequest(BaseModel):
    credential: dict[str, Any]


def _resolve_rp(request: Request) -> tuple[str, str]:
    """The site a biometric unlock belongs to: APP_ORIGIN once that is set to an https address, and no other then."""
    origin = request.headers.get("origin") or APP_ORIGIN
    own = urllib.parse.urlparse(APP_ORIGIN)
    if own.scheme == "https" and own.hostname and not own.hostname.endswith("example.com"):
        site = f"https://{own.netloc.lower()}"
        if origin.lower() != site and request.headers.get("origin"):
            raise HTTPException(status_code=400, detail=f"Biometric unlock only works at {site}")
        return own.hostname, site
    parsed = urllib.parse.urlparse(origin)
    rp_id = parsed.hostname or RP_ID
    return rp_id, origin


@router.post("/login")
def login(body: LoginRequest, request: Request, response: Response):
    ip = get_client_ip(request)
    # Checked before the password is hashed: an address that keeps failing is turned away early.
    failures = AddressFailures(ip)
    attempt = LoginAttempt(ip, body.username)
    with get_db() as db:
        candidates = find_candidates(db, body.username, body.family)
    ok = matching(candidates, body.password, app_password_for_children=False)
    if not ok:
        failures.failed()
        # With exactly one account behind the name, the failure is filed under it (for the admin's failed-sign-in count).
        log_activity(
            "login_failed",
            user_id=candidates[0].user["id"] if len(candidates) == 1 else None,
            username=body.username.strip(),
            client_name=identify_client(request)[0],
            ip_address=ip,
        )
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid username or password")

    # Adults win over children: a child never signs in with a password. Only children matching is the same 403 as ever.
    adults = closest([c for c in ok if not c.child])
    if not adults:
        # Checked after the password, so a wrong guess can't tell a child's name from anyone else's.
        # Children never type a password; they pick their profile on the family device.
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Children sign in from the profile screen.")
    if len(adults) > 1:
        # The same name and password in more than one family. Nothing about which families, or how many.
        attempt.refund()
        detail = FAMILY_AMBIGUOUS if (body.family or "").strip() or "@" in body.username else FAMILY_REQUIRED
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail=detail)
    picked = adults[0]
    user, household_id, household_role, mine = picked.user, picked.household_id, picked.household_role, picked.mine

    attempt.succeeded()
    server_admin = bool(user["is_server_admin"]) or user["role"] == "admin"
    role = legacy_role(server_admin, household_role, user["role"])
    sid = uuid.uuid4().hex
    token = create_access_token(user["id"], user["username"], role, sid, household_id)
    set_session_cookie(request, response, token)
    adult_signed_in_here(request, household_id, sid)
    log_activity("login_success", user_id=user["id"], username=user["username"], client_name=identify_client(request)[0], ip_address=ip)
    with get_db() as db:
        layout = get_layout(db, user["id"])
    out: dict[str, Any] = {
        "token": token,
        "user": {
            "id": user["id"],
            "username": user["username"],
            "role": role,
            "maxVolume": user["max_volume"],
            "playerLayout": layout,
        },
        # An adult in several households is signed in to the first one and picks the right one
        # with POST /api/auth/household; older clients just keep working in the first.
        "households": mine,
        "needsHousehold": len(mine) > 1,
    }
    # With one household the app's device is made now; with several, when the household is chosen.
    if body.client == "app" and household_id and len(mine) == 1:
        out.update(app_device_for_login(request, {"id": user["id"], "username": user["username"]}, household_id, body.device_name, sid))
    return out


@router.post("/household")
def choose_household(
    body: HouseholdChoice, request: Request, response: Response, user: dict[str, Any] = Depends(require_session_user)
):
    """Re-issue the session for one of the caller's households (after sign-in, or from the user menu).

    Only a signed-in person may: an API token can't turn itself into a session or a home device.
    """
    with get_db() as db:
        mine = memberships(db, user["id"])
    picked = next((h for h in mine if h["id"] == body.id), None)
    if not picked:
        raise HTTPException(status_code=404, detail="Family not found")
    if picked["role"] not in ADULT_ROLES:
        raise HTTPException(status_code=403, detail="Children sign in from the profile screen.")
    if body.client == "app" and not may_make_app_device(request, user):
        raise HTTPException(status_code=403, detail="Sign in again to use another family on this device.")
    server_admin = bool(user.get("server_admin"))
    role = legacy_role(server_admin, picked["role"], None)
    sid = user.get("session_key")
    token = create_access_token(user["id"], user["username"], role, sid, picked["id"])
    refresh = create_refresh_token(user["id"], user["username"], role, sid, picked["id"])
    set_session_cookie(request, response, token)
    if sid:
        extend_ties(sid)
        adult_signed_in_here(request, picked["id"], sid)
    with get_db() as db:
        layout = get_layout(db, user["id"])
    out: dict[str, Any] = {
        "token": token,
        "refreshToken": refresh,
        "household": picked,
        "households": mine,
        "user": {"id": user["id"], "username": user["username"], "role": role, "maxVolume": user["max_volume"], "playerLayout": layout},
    }
    if body.client == "app":
        out.update(app_device_for_login(request, user, picked["id"], body.device_name, sid))
    return out


@router.patch("/me")
def update_me(body: UpdateMeRequest, user: dict[str, Any] = Depends(require_session_user)):
    """An adult renames their account and/or changes their PIN (the current PIN is needed to change it)."""
    if user.get("household_role") == "kid":
        raise HTTPException(status_code=403, detail="Ask a parent to change this")
    new_name = clean_username(body.username) if body.username is not None else None
    new_pin = clean_pin(body.new_pin) if body.new_pin is not None else None
    if new_name is None and new_pin is None:
        raise HTTPException(status_code=400, detail="Nothing to change")
    if new_pin is not None and user.get("parent_pin_hash"):
        attempt = PinAttempt(user["id"])
        if not verify_secret((body.current_pin or "").strip(), user["parent_pin_hash"]):
            raise HTTPException(status_code=403, detail="Incorrect PIN")
        attempt.succeeded()
    with get_db() as db:
        # The check and the write share one lock: the database no longer keeps names apart.
        begin_write(db)
        if new_name is not None and new_name != user["username"]:
            # Unique among the people of every family this person belongs to (or among accounts without a family).
            ensure_name_free(db, new_name, household_ids_of(db, user["id"]), user["id"])
            db.execute("UPDATE users SET username = ? WHERE id = ?", (new_name, user["id"]))
        if new_pin is not None:
            db.execute("UPDATE users SET parent_pin_hash = ? WHERE id = ?", (hash_secret(new_pin), user["id"]))
        row = db.execute("SELECT username, parent_pin_hash FROM users WHERE id = ?", (user["id"],)).fetchone()
    return {"id": user["id"], "username": row["username"], "hasParentPin": bool(row["parent_pin_hash"])}


@router.post("/password")
def change_password(
    body: ChangePasswordRequest,
    request: Request,
    response: Response,
    user: dict[str, Any] = Depends(require_session_user),
):
    """An adult changes their password. Every other sign-in of theirs ends; this one carries on with a new token.

    Home devices and API tokens stay. The current password is checked with the same limits as signing in.
    """
    if user.get("household_role") == "kid" or user.get("role") == "kid":
        raise HTTPException(status_code=403, detail="Ask a parent to change this")
    attempt = LoginAttempt(get_client_ip(request), user["username"])
    with get_db() as db:
        row = db.execute("SELECT password_hash FROM users WHERE id = ?", (user["id"],)).fetchone()
    if not row or not check_password(body.current_password, row["password_hash"]):
        raise HTTPException(status_code=403, detail="That current password is not right.")
    attempt.succeeded()
    new_password = clean_password(body.new_password, user["username"])
    if new_password == body.current_password:
        raise HTTPException(status_code=400, detail="Choose a password that is different from the current one.")
    old_key = user.get("session_key")
    with get_db() as db:
        db.execute(
            "UPDATE users SET password_hash = ?, token_version = token_version + 1 WHERE id = ?",
            (hash_secret(new_password), user["id"]),
        )
    # The old sign-ins are over, so are their open playback sessions and track links.
    end_playback_sessions(user_id=user["id"])
    token = create_access_token(user["id"], user["username"], user["role"], household_id=user.get("household_id"))
    claims = decode_access_token(token)
    refresh = create_refresh_token(
        user["id"], user["username"], user["role"], claims["sid"] if claims else None, user.get("household_id")
    )
    if claims:
        # A sign-in that belongs to a home device stays the device's: removing the device still ends it.
        carry_ties(old_key, session_key(token, claims))
    set_session_cookie(request, response, token)
    log_activity("password_changed", user_id=user["id"], username=user["username"], client_name=identify_client(request)[0], ip_address=get_client_ip(request))
    if body.client == "app":
        return {"ok": True, "token": token, "refreshToken": refresh}
    return {"ok": True}


@router.post("/logout")
def logout(request: Request, response: Response):
    for token in (extract_token_from_request(request), request.headers.get("x-refresh-token")):
        if token:
            sign_out(token)
    response.delete_cookie(AUTH_COOKIE_NAME)
    return {"ok": True}


def _can_lock(user: dict[str, Any]) -> bool:
    """A device can only be locked when some PIN can unlock it again: the person's own (an adult's), or an adult's of their household."""
    if user.get("household_role") != "kid" and user.get("parent_pin_hash"):
        return True
    if not user.get("household_id"):
        return False
    with get_db() as db:
        return any(a["parent_pin_hash"] for a in household_adults(db, user["household_id"]))


@router.get("/me")
def me(user: dict[str, Any] = Depends(require_user)):
    with get_db() as db:
        cred_count = db.execute(
            "SELECT COUNT(*) AS cnt FROM webauthn_credentials WHERE user_id = ?",
            (user["id"],),
        ).fetchone()["cnt"]
        look = db.execute("SELECT avatar, color FROM users WHERE id = ?", (user["id"],)).fetchone()
        layout = get_layout(db, user["id"])
        support_hidden = get_prefs(db, user["id"])["support_hidden"] == "1"
        in_family = user.get("household_id") and user.get("household_role") in ADULT_ROLES
        listening_for = get_listening_for(db, user["id"], user["household_id"]) if in_family else None
        rules = get_rules(db, user["id"]) if user.get("household_role") == "kid" else None
        cast_mode = get_mode(db, user["id"]) if rules else None
        mine = memberships(db, user["id"]) if user.get("household_role") != "kid" else []
    active = next((h for h in mine if h["id"] == user.get("household_id")), None)
    if not active and user.get("household_id"):
        with get_db() as db:
            row = db.execute("SELECT id, name FROM households WHERE id = ?", (user["household_id"],)).fetchone()
        active = {"id": row["id"], "name": row["name"], "role": user["household_role"]} if row else None
    return {
        "user": {
            "id": user["id"],
            "username": user["username"],
            "role": user["role"],
            "maxVolume": user["max_volume"],
            "addCards": add_cards_mode(user),
            "avatar": look["avatar"] if look else None,
            "color": look["color"] if look else None,
            "avatarUrl": avatar_url(user["id"]),
            "playerLayout": layout,
            "hasParentPin": bool(user.get("parent_pin_hash")),
            "canLock": _can_lock(user),
            "supportHidden": support_hidden,
            "listeningFor": listening_for,
            "hasBiometrics": cred_count > 0,
            "locked": bool(user.get("locked")),
            "parentUnlocked": bool(user.get("parent_unlocked")),
            "childRules": {
                "storyLock": bool(rules["story_lock"]),
                "storyLockSlug": rules["story_lock_slug"] if rules["story_lock"] else None,
                "curated": bool(rules["curated"]),
                # The app hides its Cast button unless this is "chosen" or "any".
                "castMode": cast_mode,
            }
            if rules
            else None,
            "rest": rest_status(user),
            "serverAdmin": bool(user.get("server_admin")),
            "household": active,
            "households": mine,
        },
        "server_admin": bool(user.get("server_admin")),
        "household": active,
        "households": mine,
    }


@router.post("/lock")
def lock(request: Request, user: dict[str, Any] = Depends(require_user)):
    if not _can_lock(user):
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="Set a parent PIN before locking")
    if user.get("session_key"):
        set_parent_lock(user["session_key"], True)
        lock_devices(request, user, True)
    return {"locked": True}


@router.post("/end-unlock")
def end_unlock(user: dict[str, Any] = Depends(require_user)):
    """The grown-up is done on the child's profile: back to the child's own shelf."""
    if user.get("session_key"):
        clear_parent_unlocked(user["session_key"])
    return {"parentUnlocked": False}


def _unlock(request: Request, user: dict[str, Any]) -> dict[str, bool]:
    if user.get("session_key"):
        set_parent_lock(user["session_key"], False)
        lock_devices(request, user, False)
        if user.get("household_role") == "kid":
            set_parent_unlocked(user["session_key"])
    return {"unlocked": True}


def _unlock_with_household_pin(body: PinVerifyRequest, request: Request, user: dict[str, Any]) -> dict[str, bool]:
    """Unlock with an adult's PIN: the person's own (an adult), or any adult of the session's household.

    Another household's PINs, and a child's own PIN, never unlock. Guesses are limited per person and
    per household.
    """
    attempt = ScopedPinAttempt(user_id=user["id"], household_id=user.get("household_id"))
    if user.get("household_role") != "kid" and user.get("parent_pin_hash") and verify_secret(body.pin, user["parent_pin_hash"]):
        attempt.succeeded()
        return _unlock(request, user)
    if user.get("household_id"):
        with get_db() as db:
            adults = household_adults(db, user["household_id"])
        for row in adults:
            if row["parent_pin_hash"] and verify_secret(body.pin, row["parent_pin_hash"]):
                attempt.succeeded()
                return _unlock(request, user)
    raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Incorrect Parent PIN")


@router.post("/verify-pin")
def verify_pin(body: PinVerifyRequest, request: Request, user: dict[str, Any] = Depends(require_user)):
    return _unlock_with_household_pin(body, request, user)


@router.post("/parent-unlock")
def parent_unlock(body: PinVerifyRequest, request: Request, user: dict[str, Any] = Depends(require_user)):
    """On a child's session: the PIN of any adult in the child's household lifts the parent lock."""
    return _unlock_with_household_pin(body, request, user)


@router.get("/tokens")
def list_tokens(user: dict[str, Any] = Depends(require_session_user)):
    with get_db() as db:
        rows = db.execute(
            "SELECT id, name, last_used_at, created_at, expires_at, scope FROM api_tokens WHERE user_id = ? ORDER BY created_at DESC",
            (user["id"],),
        ).fetchall()
    return {"tokens": [dict(r) for r in rows]}


@router.post("/tokens")
def create_token(body: CreateTokenRequest, user: dict[str, Any] = Depends(require_session_user)):
    """Make an API token. Only a signed-in person may; a token can't make more tokens."""
    if body.scope not in TOKEN_SCOPES:
        raise HTTPException(status_code=400, detail="Scope must be full, queue or mcp")
    if body.expires_days is not None and not 1 <= body.expires_days <= 3650:
        raise HTTPException(status_code=400, detail="Expiry must be between 1 and 3650 days, or never")
    raw_token = "yt_" + secrets.token_urlsafe(32)
    tok_hash = hashlib.sha256(raw_token.encode("utf-8")).hexdigest()
    tok_id = f"tok-{uuid.uuid4().hex[:12]}"
    now = time.time()
    expires_at = int(now + body.expires_days * 86400) if body.expires_days is not None else None
    name = body.name.strip() or "Device Token"
    with get_db() as db:
        db.execute(
            "INSERT INTO api_tokens (id, user_id, name, token_hash, created_at, expires_at, scope) VALUES (?, ?, ?, ?, ?, ?, ?)",
            (tok_id, user["id"], name, tok_hash, now, expires_at, body.scope),
        )
    return {"id": tok_id, "name": name, "token": raw_token, "expires_at": expires_at, "scope": body.scope}


@router.delete("/tokens/{token_id}")
def delete_token(token_id: str, user: dict[str, Any] = Depends(require_session_user)):
    with get_db() as db:
        db.execute("DELETE FROM api_tokens WHERE id = ? AND user_id = ?", (token_id, user["id"]))
    return {"ok": True}


@router.post("/webauthn/register/options")
def webauthn_register_options(request: Request, user: dict[str, Any] = Depends(require_session_user)):
    if user["role"] not in ("admin", "parent"):
        raise HTTPException(status_code=403, detail="Only parent/admin accounts can register biometric unlock")
    rp_id, _ = _resolve_rp(request)
    opts = generate_registration_options(
        rp_id=rp_id,
        rp_name=RP_NAME,
        user_id=user["id"].encode("utf-8"),
        user_name=user["username"],
        authenticator_selection=AuthenticatorSelectionCriteria(
            user_verification=UserVerificationRequirement.REQUIRED,
        ),
    )
    challenge_b64 = bytes_to_base64url(opts.challenge)
    _remember_challenge(challenge_b64, user["id"])
    return {"options": options_to_json(opts)}


@router.post("/webauthn/register/verify")
def webauthn_register_verify(
    body: WebAuthnFinishRegRequest,
    request: Request,
    user: dict[str, Any] = Depends(require_session_user),
):
    rp_id, origin = _resolve_rp(request)
    # Extract challenge from clientDataJSON
    try:
        client_data_b64 = body.credential["response"]["clientDataJSON"]
        import json
        client_data = json.loads(base64url_to_bytes(client_data_b64).decode("utf-8"))
        challenge_b64 = client_data["challenge"]
    except Exception as exc:
        raise HTTPException(status_code=400, detail=f"Invalid credential payload: {exc}")

    entry = WEBAUTHN_CHALLENGES.pop(challenge_b64, None)
    if not entry or entry[0] != user["id"] or entry[1] < time.time():
        raise HTTPException(status_code=400, detail="Registration challenge expired or invalid")

    verification = verify_registration_response(
        credential=body.credential,
        expected_challenge=base64url_to_bytes(challenge_b64),
        expected_rp_id=rp_id,
        expected_origin=origin,
        require_user_verification=True,
    )

    cred_id_b64 = bytes_to_base64url(verification.credential_id)
    pub_b64 = base64.b64encode(verification.credential_public_key).decode("ascii")
    with get_db() as db:
        db.execute(
            """
            INSERT OR REPLACE INTO webauthn_credentials (id, user_id, credential_id, public_key, sign_count, device_name, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            (
                f"wa-{uuid.uuid4().hex[:12]}",
                user["id"],
                cred_id_b64,
                pub_b64,
                verification.sign_count,
                body.device_name,
                time.time(),
            ),
        )
    return {"ok": True}


def _household_credentials(db: sqlite3.Connection, user: dict[str, Any]) -> list[sqlite3.Row]:
    """Biometric credentials of the adults of the session's household (and the person's own, if an adult)."""
    return db.execute(
        """
        SELECT wc.credential_id, wc.user_id FROM webauthn_credentials wc
        JOIN users u ON u.id = wc.user_id
        WHERE u.is_active = 1 AND (
            wc.user_id IN (SELECT user_id FROM household_members WHERE household_id = ? AND role IN ('owner', 'parent'))
            OR (wc.user_id = ? AND ? != 'kid')
        )
        """,
        (user.get("household_id") or "", user["id"], user.get("household_role") or ""),
    ).fetchall()


@router.post("/webauthn/unlock/options")
def webauthn_unlock_options(request: Request, user: dict[str, Any] = Depends(require_user)):
    rp_id, _ = _resolve_rp(request)
    with get_db() as db:
        rows = _household_credentials(db, user)
    if not rows:
        raise HTTPException(status_code=404, detail="No biometric credentials registered")

    allow = [PublicKeyCredentialDescriptor(id=base64url_to_bytes(r["credential_id"])) for r in rows]
    opts = generate_authentication_options(
        rp_id=rp_id,
        allow_credentials=allow,
        user_verification=UserVerificationRequirement.REQUIRED,
    )
    challenge_b64 = bytes_to_base64url(opts.challenge)
    _remember_challenge(challenge_b64, user["id"])
    return {"options": options_to_json(opts)}


@router.post("/webauthn/unlock/verify")
def webauthn_unlock_verify(
    body: WebAuthnFinishAuthRequest,
    request: Request,
    user: dict[str, Any] = Depends(require_user),
):
    rp_id, origin = _resolve_rp(request)
    try:
        import json
        client_data = json.loads(base64url_to_bytes(body.credential["response"]["clientDataJSON"]).decode("utf-8"))
        challenge_b64 = client_data["challenge"]
        cred_id = body.credential["id"]
    except Exception as exc:
        raise HTTPException(status_code=400, detail=f"Invalid assertion payload: {exc}")

    entry = WEBAUTHN_CHALLENGES.pop(challenge_b64, None)
    if not entry or entry[0] != user["id"] or entry[1] < time.time():
        raise HTTPException(status_code=400, detail="Biometric challenge expired")

    with get_db() as db:
        cred = db.execute(
            "SELECT id, public_key, sign_count FROM webauthn_credentials WHERE credential_id = ?",
            (cred_id,),
        ).fetchone()
        # Only a credential of an adult in this session's household may unlock it.
        allowed = {r["credential_id"] for r in _household_credentials(db, user)}
    if not cred or cred_id not in allowed:
        raise HTTPException(status_code=404, detail="Unknown biometric credential")

    verification = verify_authentication_response(
        credential=body.credential,
        expected_challenge=base64url_to_bytes(challenge_b64),
        expected_rp_id=rp_id,
        expected_origin=origin,
        credential_public_key=base64.b64decode(cred["public_key"]),
        credential_current_sign_count=cred["sign_count"],
        require_user_verification=True,
    )
    with get_db() as db:
        db.execute(
            "UPDATE webauthn_credentials SET sign_count = ? WHERE id = ?",
            (verification.new_sign_count, cred["id"]),
        )
    return _unlock(request, user)
