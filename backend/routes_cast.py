"""Casting to speakers and TVs.

  GET    /api/cast/devices               the family's cast devices (an adult), or a child's own choice and allowed devices
  POST   /api/cast/devices               {deviceId, name}: add a device or rename it (adults of the household)
  DELETE /api/cast/devices/{deviceId}    take it off the list and off every child (adults of the household)
  POST   /api/cast/sessions              {slug, deviceId, deviceName?}: a link a cast device plays one book from
  DELETE /api/cast/sessions/{id}         end a session (the id comes from the POST; only its owner)
  GET|HEAD|OPTIONS /public/cast/{token}/{track}   one track, ranges supported, no sign-in
  GET|HEAD|OPTIONS /public/cast/{token}/cover     the book's picture

The two public paths are the only ones that answer cross-origin requests from any site (a cast receiver loads media from
its own origin), and only without credentials. Every request re-checks the person's rules; see cast.py.
"""
from __future__ import annotations

import json
import time
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from pydantic import BaseModel

from . import abs_cards
from .archives import build_range_response, ensure_audio_extracted, get_card_by_slug
from .auth import USER_COLUMNS, _with_household, get_client_ip, require_member, require_session_household_adult, require_session_user
from .card_overrides import apply_track_titles
from .cast import (
    CAST_MODES,
    IMAGE_TYPES,
    MAX_DEVICES,
    audio_content_type,
    child_device_ids,
    child_devices,
    clean_device_id,
    clean_device_name,
    create_session,
    cut_extension,
    find_session,
    get_mode,
    list_devices,
    may_cast,
    parse_track,
    remove_device,
)
from .cast_cut import CutError, chapter_file, remote_source
from .chapters import chapter_marks, chapterize
from .db import get_db
from .households import role_in
from .parental import RestBlocked, check_card, enforce_rest
from .ratelimit import CastTokenGuesses
from . import routes_library
from .routes_library import IMAGE_HEADERS
from .thumbnails import cover_file_for_url

router = APIRouter(tags=["cast"])

CORS_HEADERS = {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Expose-Headers": "Content-Range, Content-Length, Accept-Ranges",
}
PRIVATE_HEADERS = {"Cache-Control": "private, no-store", "Referrer-Policy": "no-referrer"}
PUBLIC_HEADERS = {**CORS_HEADERS, **PRIVATE_HEADERS}
PREFLIGHT_HEADERS = {
    **PUBLIC_HEADERS,
    "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
    "Access-Control-Allow-Headers": "Range",
    "Access-Control-Max-Age": "600",
}


# ---------------------------------------------------------------------------
# The family's devices
# ---------------------------------------------------------------------------


class DeviceBody(BaseModel):
    deviceId: str
    name: str


class SessionBody(BaseModel):
    slug: str
    deviceId: str
    deviceName: str | None = None


def _is_child(user: dict[str, Any]) -> bool:
    return user.get("household_role") == "kid"


def _devices_out(user: dict[str, Any]) -> dict[str, Any]:
    """What this person may see: an adult the whole list, a child only their own choice and its devices."""
    with get_db() as db:
        if _is_child(user):
            mode = get_mode(db, user["id"])
            devices = child_devices(db, user["household_id"], user["id"]) if mode == "chosen" else []
            return {"adult": False, "castMode": mode, "devices": devices, "maxDevices": MAX_DEVICES}
        return {"adult": True, "castMode": "any", "devices": list_devices(db, user["household_id"]), "maxDevices": MAX_DEVICES}


@router.get("/api/cast/devices")
def get_devices(user: dict[str, Any] = Depends(require_member)):
    return _devices_out(user)


@router.post("/api/cast/devices")
def put_device(body: DeviceBody, adult: dict[str, Any] = Depends(require_session_household_adult)):
    device_id = clean_device_id(body.deviceId)
    name = clean_device_name(body.name)
    if not device_id:
        raise HTTPException(status_code=400, detail="That device ID is not valid")
    if not name:
        raise HTTPException(status_code=400, detail="Give the device a name")
    with get_db() as db:
        # BEGIN IMMEDIATE so two adds at once can't both slip under the limit.
        db.execute("BEGIN IMMEDIATE")
        known = db.execute(
            "SELECT 1 FROM cast_devices WHERE household_id = ? AND device_id = ?", (adult["household_id"], device_id)
        ).fetchone()
        if known:
            db.execute("UPDATE cast_devices SET name = ? WHERE household_id = ? AND device_id = ?", (name, adult["household_id"], device_id))
        else:
            count = db.execute("SELECT COUNT(*) AS n FROM cast_devices WHERE household_id = ?", (adult["household_id"],)).fetchone()["n"]
            if count >= MAX_DEVICES:
                raise HTTPException(status_code=409, detail=f"A family can have up to {MAX_DEVICES} cast devices")
            db.execute(
                "INSERT INTO cast_devices (household_id, device_id, name, added_at) VALUES (?, ?, ?, ?)",
                (adult["household_id"], device_id, name, time.time()),
            )
    return _devices_out(adult)


@router.delete("/api/cast/devices/{device_id}")
def delete_device(device_id: str, adult: dict[str, Any] = Depends(require_session_household_adult)):
    if not clean_device_id(device_id):
        raise HTTPException(status_code=404, detail="Device not found")
    with get_db() as db:
        if not remove_device(db, adult["household_id"], device_id):
            raise HTTPException(status_code=404, detail="Device not found")
    return _devices_out(adult)


# ---------------------------------------------------------------------------
# Sessions
# ---------------------------------------------------------------------------


def _source_name(track: dict[str, Any]) -> str:
    return str(track.get("audioFileName") or track.get("audioMember") or "")


def _cast_card(card: dict[str, Any]) -> dict[str, Any]:
    """The card as a cast device sees it: one track per chapter for a one-file book, else one per file."""
    return apply_track_titles(chapterize(card) if chapter_marks(card) else card)


def _playable(card: dict[str, Any], track: dict[str, Any]) -> bool:
    return bool(track.get("audioMember")) or card.get("source") == abs_cards.SOURCE_NAME


def _track_type(card: dict[str, Any], track: dict[str, Any]) -> str:
    if card.get("chapterTracks"):  # a cut: its type follows the file the cut is written as
        return audio_content_type("x" + cut_extension(_source_name(track)))
    return audio_content_type(_source_name(track), track.get("mimeType"))


def _cover(card: dict[str, Any]):
    """(file, content type) for the book's own picture, or None."""
    url = card.get("coverUrl") or ""
    if not (url.startswith("/cache/") or url.startswith("/api/card-art/")):
        return None
    path = cover_file_for_url(url)
    if not path or path.suffix.lower() not in IMAGE_TYPES:
        return None
    if url.startswith("/cache/"):
        try:
            if path.resolve().relative_to(routes_library.CACHE_DIR.resolve()).parts[0] != card["slug"]:
                return None
        except (ValueError, IndexError):
            return None
    return path, IMAGE_TYPES[path.suffix.lower()]


def _check_may_cast(user: dict[str, Any], device_id: str) -> None:
    """A child needs casting turned on and, when it is limited to chosen devices, this device on their list."""
    if not _is_child(user):
        return
    with get_db() as db:
        mode = get_mode(db, user["id"])
        allowed = set(child_device_ids(db, user["id"]))
    if mode not in CAST_MODES or mode == "off":
        raise HTTPException(status_code=403, detail="Casting is turned off for this profile")
    if not may_cast(mode, allowed, device_id):
        raise HTTPException(status_code=403, detail="This profile can't cast to that device")


@router.post("/api/cast/sessions")
def start_session(body: SessionBody, user: dict[str, Any] = Depends(require_session_user)):
    device_id = clean_device_id(body.deviceId)
    if not device_id:
        raise HTTPException(status_code=400, detail="That device ID is not valid")
    name = clean_device_name(body.deviceName) or ""
    if not body.slug or len(body.slug) > 200:
        raise HTTPException(status_code=404, detail="Card not found")
    _check_may_cast(user, device_id)
    enforce_rest(user)
    card = check_card(user, get_card_by_slug(body.slug), "Card not found")
    shown = _cast_card(card)
    tracks = [t for t in shown["tracks"] if _playable(card, t)]
    if not tracks:
        raise HTTPException(status_code=404, detail="Audio track not found")
    with get_db() as db:
        row = db.execute("SELECT token_version FROM users WHERE id = ?", (user["id"],)).fetchone()
        session_id, token, expires = create_session(db, user, body.slug, device_id, name, row["token_version"] if row else 0)
    base = f"/public/cast/{token}"
    cover = _cover(card)
    meta = card.get("card") or {}
    return {
        "id": session_id,
        "token": token,
        "expiresAt": int(expires),
        "title": meta.get("Title") or "",
        "author": meta.get("Author") or "",
        "tracks": [
            {
                "num": t["num"],
                "title": t.get("title") or f"Track {t['num']}",
                "duration": float(t.get("duration") or 0),
                "url": f"{base}/{t['num']}",
                "contentType": _track_type(shown, t),
            }
            for t in tracks
        ],
        "cover": {"url": f"{base}/cover", "contentType": cover[1]} if cover else None,
    }


@router.delete("/api/cast/sessions/{session_id}")
def end_session(session_id: str, user: dict[str, Any] = Depends(require_session_user)):
    with get_db() as db:
        done = db.execute("DELETE FROM cast_sessions WHERE id = ? AND user_id = ?", (session_id, user["id"])).rowcount
    if not done:
        raise HTTPException(status_code=404, detail="Session not found")
    return {"ok": True}


# ---------------------------------------------------------------------------
# The public links
# ---------------------------------------------------------------------------


class _Refused(Exception):
    """Any reason a link doesn't work. Always the same answer, so nothing is learned from it."""


def _not_found() -> Response:
    return Response(content='{"detail":"Not found"}', status_code=404, media_type="application/json", headers=PUBLIC_HEADERS)


def _authorize(token: str, request: Request) -> tuple[Any, dict[str, Any], dict[str, Any]]:
    """(session, person, card) when the link works right now. Raises _Refused, or RestBlocked when it is rest time."""
    guesses = CastTokenGuesses(get_client_ip(request))
    with get_db() as db:
        session = find_session(db, token)
        if session is None:
            guesses.check()
            guesses.failed()
            raise _Refused
        if session["expires_at"] <= time.time():
            raise _Refused
        user_row = db.execute(f"SELECT {USER_COLUMNS}, token_version FROM users WHERE id = ?", (session["user_id"],)).fetchone()
        if not user_row or not user_row["is_active"] or user_row["token_version"] != session["token_version"]:
            raise _Refused
        if session["sign_in_key"] and db.execute("SELECT 1 FROM revoked_sessions WHERE key = ?", (session["sign_in_key"],)).fetchone():
            raise _Refused
        household = session["household_id"]
        if household:
            gone = db.execute(
                "SELECT revoked_at FROM membership_revocations WHERE user_id = ? AND household_id = ?", (session["user_id"], household)
            ).fetchone()
            if (gone and session["created_at"] < gone["revoked_at"]) or role_in(db, session["user_id"], household) is None:
                raise _Refused
        user = _with_household(db, dict(user_row), household)
        if user["household_id"] != household:
            raise _Refused
    # The child's casting choice and the device, as of now.
    try:
        _check_may_cast(user, session["device_id"])
    except HTTPException:
        raise _Refused from None
    enforce_rest(user)
    try:
        card = check_card(user, get_card_by_slug(session["card_slug"]), "Audio track not found")
    except HTTPException:
        raise _Refused from None
    return session, user, card


def _public_headers(resp: Response, content_type: str | None, extra: dict[str, str] | None = None) -> Response:
    for k, v in {**PUBLIC_HEADERS, **(extra or {})}.items():
        resp.headers[k] = v
    if content_type and resp.status_code in (200, 206):
        resp.headers["content-type"] = content_type
    return resp


def _head_only(resp: Response) -> Response:
    """A HEAD answer: the same status and headers as the GET, no body. Anything still open behind it is closed."""
    background = getattr(resp, "background", None)
    if background is not None:
        background.func(*background.args, **background.kwargs)
    return Response(status_code=resp.status_code, headers=dict(resp.headers))


def _guard(handler):
    """Turn every refusal into the same 404, and a rest time into a bare 403."""

    def wrapper(token: str, what: str, request: Request):
        try:
            return handler(token, what, request)
        except _Refused:
            return _not_found()
        except RestBlocked:
            return Response(status_code=403, headers=PUBLIC_HEADERS)
        except CutError as exc:
            print(f"[warn] cast: could not prepare a chapter: {exc}")
            return Response(content='{"detail":"Could not prepare this track"}', status_code=502, media_type="application/json", headers=PUBLIC_HEADERS)
        except HTTPException as exc:
            # Too many wrong links (429, with its Retry-After), or the audio source (the archive, or the Audiobookshelf
            # server) failing: answer plainly, still with the CORS headers.
            detail = exc.detail if exc.status_code == 429 else "Not available"
            return Response(
                content=json.dumps({"detail": detail}),
                status_code=exc.status_code,
                media_type="application/json",
                headers={**PUBLIC_HEADERS, **(exc.headers or {})},
            )

    return wrapper


def _serve_cover(token: str, _what: str, request: Request) -> Response:
    _session, _user, card = _authorize(token, request)
    cover = _cover(card)
    if not cover:
        raise _Refused
    path, ctype = cover
    resp = build_range_response(request, path)
    resp = _public_headers(resp, ctype, {**IMAGE_HEADERS})
    return _head_only(resp) if request.method == "HEAD" else resp


def _serve_track(token: str, what: str, request: Request) -> Response:
    number = parse_track(what)
    if number is None:
        # Still a guess about a token, so the token is checked first: a wrong token never learns anything from the track part.
        _authorize(token, request)
        raise _Refused
    _session, _user, card = _authorize(token, request)
    shown = _cast_card(card)
    track = next((t for t in shown["tracks"] if t["num"] == number), None)
    if track is None or not _playable(card, track):
        raise _Refused
    ctype = _track_type(shown, track)
    slug = card["slug"]

    if shown.get("chapterTracks"):
        file_track = int(track["fileTrack"])
        if card.get("source") == abs_cards.SOURCE_NAME:
            get_source = lambda: remote_source(slug, file_track)  # noqa: E731
        else:
            def get_source():
                found = ensure_audio_extracted(slug, file_track, prefetch=False)
                return found[2] if found else None
        path = chapter_file(slug, file_track, float(track["startSec"]), float(track["endSec"]), _source_name(track), get_source)
        resp = build_range_response(request, path)
    elif card.get("source") == abs_cards.SOURCE_NAME:
        proxied = abs_cards.proxy_track(slug, number, request.headers.get("range"))
        if not proxied:
            raise _Refused
        resp = proxied[2]
    else:
        found = ensure_audio_extracted(slug, number)
        if not found:
            raise _Refused
        resp = build_range_response(request, found[2])
    resp = _public_headers(resp, ctype)
    return _head_only(resp) if request.method == "HEAD" else resp


_cover_guard = _guard(_serve_cover)
_track_guard = _guard(_serve_track)


@router.api_route("/public/cast/{token}/cover", methods=["GET", "HEAD"])
def cast_cover(token: str, request: Request):
    return _cover_guard(token, "cover", request)


@router.api_route("/public/cast/{token}/{track}", methods=["GET", "HEAD"])
def cast_track(token: str, track: str, request: Request):
    return _track_guard(token, track, request)


@router.options("/public/cast/{token}/cover")
@router.options("/public/cast/{token}/{track}")
def cast_preflight(token: str, track: str = ""):
    return Response(status_code=204, headers=PREFLIGHT_HEADERS)
