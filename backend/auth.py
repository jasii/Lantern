from __future__ import annotations

import hashlib
import re
import ipaddress
import logging
import time
import uuid
from typing import Any

import jwt
from fastapi import Depends, HTTPException, Request, status

from .config import AUTH_COOKIE_NAME, JWT_ALGORITHM, JWT_EXPIRE_HOURS, JWT_SECRET, TRUSTED_PROXIES
from .db import get_db
from .households import ADULT_ROLES, household_of, legacy_role, resolve_active  # noqa: F401 (household_of is re-exported)


log = logging.getLogger("lantern.auth")

FORWARDED_HEADERS = ("x-forwarded-for", "x-forwarded-proto", "x-real-ip")
_warned_peers: set[str] = set()


def _as_address(value: str | None) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    try:
        address = ipaddress.ip_address((value or "").strip())
    except ValueError:
        return None
    return address.ipv4_mapped if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped else address


def is_trusted_proxy(value: str | None) -> bool:
    """Whether this address is one of TRUSTED_PROXIES, the only peers whose forwarded headers are believed."""
    address = _as_address(value)
    return address is not None and any(address in network for network in TRUSTED_PROXIES)


def warn_untrusted_forwarding(peer: str | None, headers: Any) -> None:
    """Log once per peer that sends forwarded headers without being trusted, so a wrong TRUSTED_PROXIES shows up."""
    key = peer or "unknown"
    if key in _warned_peers or len(_warned_peers) > 1000:
        return
    if any(headers.get(name) for name in FORWARDED_HEADERS):
        _warned_peers.add(key)
        log.warning(
            "Ignoring X-Forwarded-* headers from %s because it is not in TRUSTED_PROXIES. "
            "Behind a reverse proxy, add the proxy's address to TRUSTED_PROXIES.",
            key,
        )


def client_ip_from(peer: str | None, xff: str | None, real_ip: str | None) -> str:
    """The client's address: the peer itself unless it is a trusted proxy, then the right-most
    X-Forwarded-For entry that is not a trusted proxy too (earlier entries come from the client and can be faked)."""
    if not is_trusted_proxy(peer):
        return peer or "unknown"
    valid: list[str] = []
    for entry in (xff or "").split(","):
        entry = entry.strip()
        if not entry:
            continue
        if _as_address(entry) is None:
            log.warning("Skipping invalid address %r in X-Forwarded-For", entry[:64])
            continue
        valid.append(entry)
    for entry in reversed(valid):
        if not is_trusted_proxy(entry):
            return entry
    if valid:
        return valid[0]
    if real_ip and _as_address(real_ip) is not None:
        return real_ip.strip()
    return peer or "unknown"


def get_client_ip(request: Request) -> str:
    peer = request.client.host if request.client else None
    if not is_trusted_proxy(peer):
        warn_untrusted_forwarding(peer, request.headers)
    return client_ip_from(peer, request.headers.get("x-forwarded-for"), request.headers.get("x-real-ip"))


def forwarded_https(peer: str | None, proto_header: str | None) -> bool:
    """X-Forwarded-Proto says https, and it came from a trusted proxy."""
    return is_trusted_proxy(peer) and (proto_header or "").split(",")[0].strip().lower() == "https"


def is_https(request: Request) -> bool:
    peer = request.client.host if request.client else None
    if not is_trusted_proxy(peer):
        warn_untrusted_forwarding(peer, request.headers)
    return request.url.scheme == "https" or forwarded_https(peer, request.headers.get("x-forwarded-proto"))


REFRESH_EXPIRE_DAYS = 90


def _token_version(user_id: str) -> int:
    with get_db() as db:
        row = db.execute("SELECT token_version FROM users WHERE id = ?", (user_id,)).fetchone()
    return row["token_version"] if row else 0


def session_key(token: str, payload: dict[str, Any]) -> str:
    """One id for a sign-in, shared by its access and refresh tokens."""
    return payload.get("sid") or hashlib.sha256(token.encode("utf-8")).hexdigest()


def _sign(user_id: str, username: str, role: str, lifetime: int, sid: str | None, **extra: Any) -> str:
    now = int(time.time())
    payload = {
        "sub": user_id,
        "username": username,
        "role": role,
        "sid": sid or uuid.uuid4().hex,
        "ver": _token_version(user_id),
        "iat": now,
        "exp": now + lifetime,
        **extra,
    }
    return jwt.encode(payload, JWT_SECRET, algorithm=JWT_ALGORITHM)


def _household_claim(household_id: str | None) -> dict[str, Any]:
    return {"household_id": household_id} if household_id else {}


def create_access_token(
    user_id: str, username: str, role: str, sid: str | None = None, household_id: str | None = None, **extra: Any
) -> str:
    return _sign(user_id, username, role, JWT_EXPIRE_HOURS * 3600, sid, **_household_claim(household_id), **extra)


def create_refresh_token(
    user_id: str, username: str, role: str, sid: str | None = None, household_id: str | None = None, **extra: Any
) -> str:
    return _sign(user_id, username, role, REFRESH_EXPIRE_DAYS * 86400, sid, typ="refresh", **_household_claim(household_id), **extra)


def app_password_fingerprint(stored_hash: str | None) -> str:
    """A short fingerprint of a child's Audiobookshelf app password hash. Tokens made with the app password carry it
    (claim `afp`), so changing or deleting the password ends them without touching the child's other sessions."""
    return hashlib.sha256(("abs-app:" + (stored_hash or "")).encode("utf-8")).hexdigest()[:16]


def abs_claims(claims: dict[str, Any]) -> dict[str, Any]:
    """The claims of an Audiobookshelf sign-in that a refreshed token must keep."""
    return {"afp": claims["afp"]} if claims.get("afp") else {}


def is_signed_out(token: str, payload: dict[str, Any]) -> bool:
    """True after a logout, or after the password changed since the token was issued."""
    if payload.get("ver", 0) != _token_version(payload.get("sub", "")):
        return True
    with get_db() as db:
        if db.execute("SELECT 1 FROM revoked_sessions WHERE key = ?", (session_key(token, payload),)).fetchone():
            return True
        household = payload.get("household_id")
        if household:
            # The person was taken out of this family after the sign-in.
            gone = db.execute(
                "SELECT revoked_at FROM membership_revocations WHERE user_id = ? AND household_id = ?",
                (payload.get("sub", ""), household),
            ).fetchone()
            if gone and float(payload.get("iat", 0)) < gone["revoked_at"]:
                return True
        if payload.get("afp"):
            row = db.execute("SELECT abs_password_hash FROM users WHERE id = ?", (payload.get("sub", ""),)).fetchone()
            if not row or app_password_fingerprint(row["abs_password_hash"]) != payload["afp"]:
                return True
    return False


def end_household_sessions(user_id: str, household_id: str) -> None:
    """End a person's sign-ins that are tied to one family (they were removed from it)."""
    with get_db() as db:
        db.execute(
            "INSERT OR REPLACE INTO membership_revocations (user_id, household_id, revoked_at) VALUES (?, ?, ?)",
            (user_id, household_id, time.time()),
        )
    # Their open playback sessions go too, so a track link they already hold stops working.
    end_playback_sessions(user_id=user_id)


def _remember_session(table: str, key: str) -> None:
    now = time.time()
    with get_db() as db:
        db.execute(f"DELETE FROM {table} WHERE expires_at < ?", (now,))
        db.execute(
            f"INSERT OR REPLACE INTO {table} (key, expires_at) VALUES (?, ?)",
            (key, now + max(REFRESH_EXPIRE_DAYS * 86400, JWT_EXPIRE_HOURS * 3600)),
        )


def sign_out(token: str) -> None:
    try:
        payload = jwt.decode(token, JWT_SECRET, algorithms=[JWT_ALGORITHM])
    except Exception:
        return
    key = session_key(token, payload)
    _remember_session("revoked_sessions", key)
    # Playback sessions this sign-in started end with it, and so do their public track links.
    end_playback_sessions(sign_in_keys=[key])


PARENT_UNLOCK_SECONDS = 15 * 60


def set_parent_lock(key: str, locked: bool) -> None:
    if locked:
        _remember_session("locked_sessions", key)
        with get_db() as db:
            db.execute("DELETE FROM parent_unlocked_sessions WHERE key = ?", (key,))
        return
    with get_db() as db:
        db.execute("DELETE FROM locked_sessions WHERE key = ?", (key,))


def clear_parent_unlocked(key: str) -> None:
    """End a parent's browse-everything unlock on a child's session, without locking the child."""
    with get_db() as db:
        db.execute("DELETE FROM parent_unlocked_sessions WHERE key = ?", (key,))


def set_parent_unlocked(key: str) -> None:
    """A parent's PIN was just entered on this child's session: it may browse everything for a short while."""
    now = time.time()
    with get_db() as db:
        db.execute("DELETE FROM parent_unlocked_sessions WHERE expires_at < ?", (now,))
        db.execute(
            "INSERT OR REPLACE INTO parent_unlocked_sessions (key, expires_at) VALUES (?, ?)",
            (key, now + PARENT_UNLOCK_SECONDS),
        )


def decode_refresh_token(token: str) -> dict[str, Any] | None:
    try:
        payload = jwt.decode(token, JWT_SECRET, algorithms=[JWT_ALGORITHM])
    except Exception:
        return None
    return payload if payload.get("typ") == "refresh" else None


def decode_access_token(token: str) -> dict[str, Any] | None:
    try:
        payload = jwt.decode(token, JWT_SECRET, algorithms=[JWT_ALGORITHM])
    except Exception:
        return None
    # A refresh token is only good for /auth/refresh, never as an access token.
    if payload.get("typ") == "refresh":
        return None
    return payload


def set_session_cookie(request: Request, response: Any, token: str) -> None:
    response.set_cookie(
        key=AUTH_COOKIE_NAME,
        value=token,
        httponly=True,
        samesite="lax",
        secure=is_https(request),
        max_age=30 * 24 * 3600,
    )


QUERY_TOKEN_PATHS = ("/api/audio/", "/api/abs/stream/", "/api/items/", "/archives/")
# The one admin route a player fetches: listening to a card that waits for approval.
QUERY_TOKEN_MEDIA = re.compile(r"/api/admin/card-submissions/[0-9a-f]+/tracks/\d+/audio")


def extract_token_from_request(request: Request) -> str | None:
    auth_header = request.headers.get("authorization", "")
    if auth_header.lower().startswith("bearer "):
        return auth_header[7:].strip()

    cookie_tok = request.cookies.get(AUTH_COOKIE_NAME)
    if cookie_tok:
        return cookie_tok.strip()

    # A token in a URL ends up in logs and history, so only media downloads, which players
    # fetch without headers, may use one.
    query_tok = request.query_params.get("token")
    if query_tok and request.method in ("GET", "HEAD") and (
        request.url.path.startswith(QUERY_TOKEN_PATHS) or QUERY_TOKEN_MEDIA.fullmatch(request.url.path)
    ):
        return query_tok.strip()

    return None


USER_COLUMNS = "id, username, role, max_volume, is_active, parent_pin_hash, is_server_admin"


def _with_household(db: Any, row: dict[str, Any], claim: str | None) -> dict[str, Any]:
    """Add the server-admin flag, the active household and the role in it; `role` keeps its old meaning."""
    server_admin = bool(row.get("is_server_admin")) or row.get("role") == "admin"
    household_id, household_role = resolve_active(db, row["id"], claim)
    row["server_admin"] = server_admin
    row["household_id"] = household_id
    row["household_role"] = household_role
    row["role"] = legacy_role(server_admin, household_role, row.get("role"))
    return row


def lookup_user_by_token(token: str, path: str | None = None) -> dict[str, Any] | None:
    """The user behind a session or API token. `path` is the request path, which an API token's scope is checked against."""
    payload = decode_access_token(token)
    if payload and payload.get("sub") and not is_signed_out(token, payload):
        with get_db() as db:
            row = db.execute(f"SELECT {USER_COLUMNS} FROM users WHERE id = ?", (payload["sub"],)).fetchone()
            if row and row["is_active"]:
                key = session_key(token, payload)
                locked = db.execute("SELECT 1 FROM locked_sessions WHERE key = ?", (key,)).fetchone()
                user = _with_household(db, dict(row), payload.get("household_id"))
                unlocked = (
                    user.get("household_role") == "kid"
                    and db.execute(
                        "SELECT 1 FROM parent_unlocked_sessions WHERE key = ? AND expires_at > ?", (key, time.time())
                    ).fetchone()
                    is not None
                )
                return {
                    **user,
                    "session_key": key,
                    "session_iat": payload.get("iat"),
                    "locked": locked is not None,
                    "parent_unlocked": unlocked and locked is None,
                }

    # Fallback: check per-device API tokens (yt_...)
    if token.startswith("yt_"):
        tok_hash = hashlib.sha256(token.encode("utf-8")).hexdigest()
        with get_db() as db:
            row = db.execute(
                """
                SELECT u.id, u.username, u.role, u.max_volume, u.is_active, u.parent_pin_hash, u.is_server_admin,
                       t.id AS token_id, t.expires_at AS token_expires_at, t.scope AS token_scope
                FROM api_tokens t
                JOIN users u ON u.id = t.user_id
                WHERE t.token_hash = ?
                """,
                (tok_hash,),
            ).fetchone()
            if row and row["is_active"]:
                if row["token_expires_at"] is not None and row["token_expires_at"] <= time.time():
                    raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="This token has expired")
                scope = row["token_scope"] or "full"
                if not token_scope_allows(scope, path):
                    raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="This token cannot be used here")
                db.execute("UPDATE api_tokens SET last_used_at = ? WHERE id = ?", (time.time(), row["token_id"]))
                user = _with_household(db, dict(row), None)
                for key in ("token_id", "token_expires_at"):
                    user.pop(key, None)
                # Marks a request made with an API token, which may not create tokens or change the password.
                return {**user, "via_token": True, "token_scope": scope}

    return None


TOKEN_SCOPES = ("full", "mcp")


def token_scope_allows(scope: str, path: str | None) -> bool:
    """`full` works everywhere, `mcp` only on /mcp. With no path only `full` passes."""
    if scope == "full":
        return True
    if path is None:
        return False
    prefix = {"mcp": "/mcp"}.get(scope)
    return prefix is not None and (path == prefix or path.startswith(prefix + "/"))


def get_optional_user(request: Request) -> dict[str, Any] | None:
    token = extract_token_from_request(request)
    if not token:
        return None
    return lookup_user_by_token(token, request.url.path)


def require_user(request: Request) -> dict[str, Any]:
    user = get_optional_user(request)
    if not user:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Authentication required",
        )
    return user


def require_unlocked(user: dict[str, Any] = Depends(require_user)) -> dict[str, Any]:
    if user.get("locked"):
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Parent lock is on")
    return user


def refuse_token(user: dict[str, Any]) -> dict[str, Any]:
    """Raise 403 when the caller is an API token. For routes that only sometimes need a signed-in person."""
    if user.get("via_token"):
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="An API token cannot do this")
    return user


def require_session_user(user: dict[str, Any] = Depends(require_unlocked)) -> dict[str, Any]:
    """A signed-in person, not an API token: for things a leaked token must not be able to do."""
    return refuse_token(user)


def require_admin(user: dict[str, Any] = Depends(require_unlocked)) -> dict[str, Any]:
    """The server admin: runs the library and the server."""
    if not user.get("server_admin"):
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Admin privileges required",
        )
    return user


require_server_admin = require_admin


def add_cards_mode(user: dict[str, Any]) -> str:
    """'off', 'ask' or 'auto': whether this sign-in may add cards. The server admin's cards always go straight in."""
    if user.get("locked"):
        return "off"
    if user.get("server_admin"):
        return "auto"
    if not user.get("household_id") or user.get("household_role") not in ADULT_ROLES:
        return "off"
    with get_db() as db:
        row = db.execute("SELECT add_cards FROM households WHERE id = ?", (user["household_id"],)).fetchone()
    return row["add_cards"] if row and row["add_cards"] in ("ask", "auto") else "off"


def require_card_adder(user: dict[str, Any] = Depends(require_unlocked)) -> dict[str, Any]:
    """The server admin, or an owner or parent of a household that may add cards."""
    if user.get("server_admin"):
        return user
    require_household_adult(require_member(user))
    if add_cards_mode(user) == "off":
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Adding cards is turned off for your family")
    return user


def require_member(user: dict[str, Any] = Depends(require_unlocked)) -> dict[str, Any]:
    """Anyone who belongs to the active household (a child included)."""
    if not user.get("household_id"):
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Not in a family")
    return user


def require_household_adult(user: dict[str, Any] = Depends(require_member)) -> dict[str, Any]:
    """An owner or parent of the active household."""
    if user.get("household_role") not in ADULT_ROLES:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Parents only")
    return user


def require_owner(user: dict[str, Any] = Depends(require_member)) -> dict[str, Any]:
    """The owner of the active household."""
    if user.get("household_role") != "owner":
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Only the family owner can do this")
    return user


def require_admin_or_household_adult(user: dict[str, Any] = Depends(require_unlocked)) -> dict[str, Any]:
    """The server admin, or an owner or parent of the active household."""
    if user.get("server_admin") or user.get("household_role") in ADULT_ROLES:
        return user
    raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Parents only")


# Account-level actions (people, credentials, devices, invites, ownership): the role check stays the
# same as the plain dependency and a signed-in person is also required, so a leaked API token can't
# take over or hand out an account.


def require_session_admin(user: dict[str, Any] = Depends(require_admin)) -> dict[str, Any]:
    return refuse_token(user)


def require_session_household_adult(user: dict[str, Any] = Depends(require_household_adult)) -> dict[str, Any]:
    return refuse_token(user)


def require_session_owner(user: dict[str, Any] = Depends(require_owner)) -> dict[str, Any]:
    return refuse_token(user)


def require_session_admin_or_household_adult(
    user: dict[str, Any] = Depends(require_admin_or_household_adult),
) -> dict[str, Any]:
    return refuse_token(user)


def end_playback_sessions(*, user_id: str | None = None, sign_in_keys: list[str] | None = None) -> None:
    """Delete Audiobookshelf playback sessions (and their live streams), which ends their public track links.

    With `user_id` every session of that person goes; with `sign_in_keys` only the ones started by those sign-ins.
    """
    if user_id is None and not sign_in_keys:
        return
    if user_id is not None:
        where, params = "user_id = ?", [user_id]
    else:
        marks = ",".join("?" for _ in sign_in_keys or [])
        where, params = f"sign_in_key IN ({marks})", list(sign_in_keys or [])
    with get_db() as db:
        db.execute(
            f"DELETE FROM active_streams WHERE session_id IN (SELECT session_id FROM abs_sessions WHERE {where})", params
        )
        db.execute(f"DELETE FROM abs_sessions WHERE {where}", params)
        # Cast links end with them (same rule: sign-out, password change, removal from the family).
        db.execute(f"DELETE FROM cast_sessions WHERE {where}", params)
