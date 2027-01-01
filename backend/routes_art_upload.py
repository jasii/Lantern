"""One-time upload links for card and collection pictures.

The MCP server hands these out so an AI agent can send a picture file with curl. The link itself is the permission: it
works for one card or collection, for one picture, for a few minutes. Links live in memory (the server runs as one
process), so a restart cancels them.
"""
from __future__ import annotations

import hashlib
import secrets
import threading
import time
from dataclasses import dataclass
from typing import Any

from fastapi import APIRouter, HTTPException, Request
from fastapi.concurrency import run_in_threadpool

from . import abs_cards, image_gen
from .artwork import UploadError, compose_upload_art, needs_card_shape_fix, read_form_upload
from .db import get_db

router = APIRouter(tags=["art-upload"])

UPLOAD_PATH = "/api/art-upload/"
LIFETIME_SECONDS = 15 * 60
MAX_LINKS = 1000


@dataclass(frozen=True)
class _Link:
    kind: str  # "card" or "collection"
    key: str
    user_id: str
    client: str
    expires_at: float


_lock = threading.Lock()
_links: dict[str, _Link] = {}


def _hash(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def make_upload_path(kind: str, key: str, user: dict[str, Any], client: str) -> str:
    """The path of a new one-time link. The caller checks that the user is the server admin and the target exists."""
    token = secrets.token_urlsafe(32)
    now = time.time()
    with _lock:
        for old in [h for h, link in _links.items() if link.expires_at <= now]:
            del _links[old]
        while len(_links) >= MAX_LINKS:
            del _links[next(iter(_links))]
        _links[_hash(token)] = _Link(kind, key, user["id"], client, now + LIFETIME_SECONDS)
    return UPLOAD_PATH + token


def _take(token: str) -> _Link | None:
    with _lock:
        link = _links.pop(_hash(token), None)
    return link if link and link.expires_at > time.time() else None


def _give_back(token: str, link: _Link) -> None:
    with _lock:
        _links[_hash(token)] = link


def _admin(user_id: str) -> dict[str, Any] | None:
    """The link's maker, if they are still an active server admin."""
    with get_db() as db:
        row = db.execute(
            "SELECT id, username FROM users WHERE id = ? AND is_active = 1 AND is_server_admin = 1", (user_id,)
        ).fetchone()
    return dict(row) if row else None


def _save(link: _Link, raw: bytes, user: dict[str, Any]) -> dict[str, Any]:
    art = compose_upload_art(raw)
    if link.kind == "collection":
        return image_gen.save_collection_art(link.key, art, user, link.client, "mcp")
    card = image_gen.save_card_art(link.key, art, user, link.client, "mcp", bool(needs_card_shape_fix(raw)))
    with get_db() as db:
        needs_fix = abs_cards.art_flag(db, link.key)
    return {"slug": link.key, "coverUrl": card.get("coverUrl"), "artNeedsFix": needs_fix}


@router.put(UPLOAD_PATH + "{token}")
async def upload_art(token: str, request: Request):
    """Saves the multipart `file` (PNG, JPEG or WebP, up to 10 MB) as the picture the link was made for."""
    link = _take(token)
    user = await run_in_threadpool(_admin, link.user_id) if link else None
    if not link or not user:
        raise HTTPException(status_code=404, detail="This upload link was used already or has expired. Ask for a new one.")
    saved = False
    try:
        raw = await read_form_upload(request)
        out = await run_in_threadpool(_save, link, raw, user)
        saved = True
        return out
    except UploadError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    except LookupError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from None
    finally:
        if not saved:  # a refused picture or a dropped connection may be tried again with the same link
            _give_back(token, link)
