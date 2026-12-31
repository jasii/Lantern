from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse
from pydantic import BaseModel

from . import collection_store as store
from . import image_gen
from .archives import build_library
from .artwork import UploadError, compose_upload_art, read_form_upload
from .auth import require_admin, require_user
from .collection_store import AUTO_PREFIX
from .db import get_db, log_activity
from .sharing import forget_collection, rekey_collection

router = APIRouter(tags=["collections"])

MAX_NAME = 60


class CreateCollection(BaseModel):
    name: str
    slugs: list[str] = []


class UpdateCollection(BaseModel):
    name: str | None = None
    slugs: list[str] | None = None


def clean_name(name: str) -> str:
    name = " ".join((name or "").split())
    if not name:
        raise HTTPException(400, "Name is required")
    if len(name) > MAX_NAME:
        raise HTTPException(400, f"Name must be {MAX_NAME} characters or fewer")
    return name


def check_slugs(cards: list[dict[str, Any]], slugs: list[str]) -> list[str]:
    known = {c["slug"] for c in cards}
    unknown = [s for s in slugs if s not in known]
    if unknown:
        raise HTTPException(400, f"Unknown books: {', '.join(unknown[:5])}")
    return list(dict.fromkeys(slugs))


def card_summary(cards: list[dict[str, Any]], slugs: list[str]) -> list[dict[str, Any]]:
    by_slug = {c["slug"]: c for c in cards}
    out = []
    for s in slugs:
        c = by_slug.get(s)
        if c:
            meta = c.get("card") or {}
            out.append({"slug": s, "title": meta.get("Title") or s, "author": meta.get("Author") or "", "cover": c.get("coverUrl"), "thumb": c.get("thumbUrl")})
    return out


def _get(db, cards, key: str) -> dict[str, Any]:
    col = store.find(db, cards, key)
    if not col:
        raise HTTPException(404, "Collection not found")
    return col


def _log(event: str, admin: dict[str, Any], client: str = "Web", **details: Any) -> None:
    log_activity(event, user_id=admin["id"], username=admin["username"], client_name=client, details=details)


@router.get("/api/admin/collections")
def list_collections(admin: dict[str, Any] = Depends(require_admin)):
    cards = build_library()
    with get_db() as db:
        cols = store.all_collections(db, cards)
    out = []
    for c in cols:
        summary = card_summary(cards, c["slugs"])
        # A picture chosen by hand, else the first book's cover (what the library shows).
        cover = store.art_url(c["art"]) or (summary[0]["cover"] if summary else None)
        from .thumbnails import collection_thumb_url

        thumb = (collection_thumb_url(c["id"] if "id" in c else c["key"], c["art"]) if c["art"] else None) or (
            summary[0].get("thumb") or summary[0]["cover"] if summary else None
        )
        out.append({**{k: v for k, v in c.items() if k != "art"}, "cards": summary, "coverUrl": cover, "thumbUrl": thumb, "customArt": bool(c["art"])})
    return {
        "collections": out,
        "library": card_summary(cards, [c["slug"] for c in cards]),
    }


@router.get("/api/collection-art/{name}")
def collection_art(name: str, user: dict[str, Any] = Depends(require_user)):
    path = store.art_path(name)
    with get_db() as db:
        row = db.execute("SELECT id FROM collections WHERE art = ?", (name,)).fetchone()
    # Someone who can't see the collection gets the same answer as for a picture that does not exist.
    if not path or not row or not store.can_see(user, str(row["id"])):
        raise HTTPException(404, "Picture not found")
    # The file name changes with the picture, so it can be kept for good.
    return FileResponse(path, media_type="image/jpeg", headers={"Cache-Control": "private, max-age=31536000, immutable", "X-Content-Type-Options": "nosniff"})


@router.put("/api/admin/collections/{key:path}/art")
async def set_collection_art(key: str, request: Request, admin: dict[str, Any] = Depends(require_admin)):
    """Sets the collection's picture from an uploaded PNG, JPEG or WebP (cropped to a card like other card art)."""
    try:
        data = await read_form_upload(request)
        art = await run_in_threadpool(compose_upload_art, data)
    except UploadError as exc:
        raise HTTPException(exc.status, str(exc)) from None
    try:
        return await run_in_threadpool(image_gen.save_collection_art, key, art, admin)
    except LookupError:
        raise HTTPException(404, "Collection not found") from None


def reset_collection_art_for(key: str, admin: dict[str, Any], client: str = "Web") -> dict[str, Any]:
    cards = build_library()
    with get_db() as db:
        col = _get(db, cards, key)
        if col["art"]:
            store.clear_art(db, int(col["key"]))
    _log("collection_art_reset", admin, client, name=col["name"])
    first = next((c for c in cards if col["slugs"] and c["slug"] == col["slugs"][0]), None)
    return {"key": col["key"], "coverUrl": first.get("coverUrl") if first else None, "customArt": False}


@router.delete("/api/admin/collections/{key:path}/art")
def reset_collection_art(key: str, admin: dict[str, Any] = Depends(require_admin)):
    """Back to the automatic picture (the first book's cover)."""
    return reset_collection_art_for(key, admin)


def create_collection_row(name: str, slugs: list[str], admin: dict[str, Any], client: str = "Web") -> dict[str, Any]:
    cards = build_library()
    name = clean_name(name)
    slugs = check_slugs(cards, slugs)
    with get_db() as db:
        if store.name_taken(db, cards, name):
            raise HTTPException(409, "A collection with that name already exists")
        row_id = store.create(db, name, slugs)
    _log("collection_create", admin, client, name=name, books=len(slugs))
    return {"key": str(row_id), "name": name}


@router.post("/api/admin/collections")
def create_collection(body: CreateCollection, admin: dict[str, Any] = Depends(require_admin)):
    out = create_collection_row(body.name, body.slugs, admin)
    from .ai_suggest import start_fill

    start_fill(out["key"])
    return out


def update_collection_row(key: str, name: str | None, slugs: list[str] | None, admin: dict[str, Any], client: str = "Web") -> dict[str, Any]:
    """Renames a collection and/or replaces its books (in the order given). Raises HTTPException."""
    cards = build_library()
    name = clean_name(name) if name is not None else None
    slugs = check_slugs(cards, slugs) if slugs is not None else None
    with get_db() as db:
        col = _get(db, cards, key)
        if name and store.name_taken(db, cards, name, except_key=key):
            raise HTTPException(409, "A collection with that name already exists")
        row_id = store.materialize(db, col)
        if name and name != col["name"]:
            db.execute("UPDATE collections SET name = ? WHERE id = ?", (name, row_id))
        if slugs is not None:
            store.set_slugs(db, row_id, slugs)
    if name and name != col["name"]:
        _log("collection_rename", admin, client, old=col["name"], new=name)
    return {"key": str(row_id)}


@router.patch("/api/admin/collections/{key:path}")
def update_collection(key: str, body: UpdateCollection, admin: dict[str, Any] = Depends(require_admin)):
    return update_collection_row(key, body.name, body.slugs, admin)


@router.delete("/api/admin/collections/{key:path}")
def delete_collection(key: str, admin: dict[str, Any] = Depends(require_admin)):
    cards = build_library()
    with get_db() as db:
        col = _get(db, cards, key)
        if col["source"] == "manual":
            store.clear_art(db, int(key))
            db.execute("DELETE FROM collections WHERE id = ?", (int(key),))
            forget_collection(db, key)
        elif col["source"] == "auto":
            store.create(db, col["name"], col["slugs"], source="auto_override", auto_name=col["name"], hidden=True)
        else:
            db.execute("UPDATE collections SET hidden = 1 WHERE id = ?", (int(key),))
    _log("collection_delete", admin, name=col["name"], source=col["source"])
    return {"ok": True}


@router.post("/api/admin/collections/{key:path}/restore")
def restore_collection(key: str, admin: dict[str, Any] = Depends(require_admin)):
    """Delete the stored row so the automatic collection comes back (also resets an override)."""
    cards = build_library()
    with get_db() as db:
        col = _get(db, cards, key)
        if col["source"] != "auto_override":
            raise HTTPException(400, "Only edited or hidden automatic collections can be restored")
        row = db.execute("SELECT auto_name FROM collections WHERE id = ?", (int(key),)).fetchone()
        store.clear_art(db, int(key))
        db.execute("DELETE FROM collections WHERE id = ?", (int(key),))
        if row and row["auto_name"]:
            rekey_collection(db, key, AUTO_PREFIX + row["auto_name"])
    _log("collection_restore", admin, name=col["name"])
    return {"ok": True}
