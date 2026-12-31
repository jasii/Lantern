"""AI-made card pictures: image settings, the provider calls, preview files, and saving art for a card or collection.

The image provider is set apart from the text model (the text provider may be Anthropic, which has no image model).
`save_card_art` / `save_collection_art` are the one place art is stored, for the upload routes, apply, and MCP tools.
Keys and prompts are never logged, and a key is scrubbed from any error text.
"""
from __future__ import annotations

import base64
import binascii
import io
import json
import re
import secrets
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Callable, Iterator

from fastapi import HTTPException
from PIL import Image

from . import abs_cards, ai, ai_models, card_overrides, icon_store, ratelimit
from . import collection_store as store
from .archives import build_library, get_card_by_slug
from .artwork import UploadError, clean_upload, compose_upload_art
from .config import CACHE_DIR
from .db import get_db, log_activity

IMAGE_PROVIDERS = ("openai", "gemini")
DEFAULT_IMAGE_MODELS = {"openai": "gpt-image-2.6-flare", "gemini": "gemini-nano-banana-2.1"}
DEFAULT_IMAGE_STYLE = (
    "A warm, kid-friendly picture-book cover illustration with soft colours and a clear single focal scene. "
    "Portrait card. Render the book title in large, legible lettering, centred near the top, with the author's name "
    "beneath it in smaller lettering. The artwork fills the rest of the card. No logos, badges or other text."
)
IMAGE_TIMEOUT = 180
NO_PICTURE = "{model} answered without a picture. Try again with other words, or choose another picture model in the AI settings."
PREVIEW_TTL = 60 * 60
MAX_EXTRA = 500
MAX_STYLE = 2000
GENERATE_LIMIT_PER_HOUR = 30

_PREVIEW_ID = re.compile(r"[A-Za-z0-9_-]{16,64}")
_MODEL_NAME = re.compile(r"[A-Za-z0-9._-]{1,120}")
_busy = threading.Lock()
_apply_lock = threading.Lock()


class ImageGenError(Exception):
    """A problem to show the admin. `status` is the HTTP status a route answers with."""

    def __init__(self, message: str, status: int = 400) -> None:
        super().__init__(message)
        self.status = status


# --- settings ---------------------------------------------------------------------------------------------------


def load_image_settings() -> dict[str, Any]:
    """provider ('' = off), model, style, and the key to use ('' if none). The text key is borrowed when the image
    provider is the same service and no image key was set."""
    text = ai.load_settings()
    provider = text.get("image_provider") or ""
    if provider not in IMAGE_PROVIDERS:
        provider = ""
    own = ai.decrypt_key(text.get("image_key_enc"))
    borrowed = bool(provider and not own and text.get("provider") == provider and text.get("api_key"))
    return {
        "provider": provider,
        "model": (text.get("image_model") or "").strip(),
        "style": (text.get("image_style") or "").strip() or DEFAULT_IMAGE_STYLE,
        "api_key": own or (text.get("api_key") if borrowed else ""),
        "borrowed_key": borrowed,
        "problem": text.get("image_problem") or "",
        "updated_at": text.get("updated_at"),
    }


def model_for(s: dict[str, Any]) -> str:
    return s["model"] or DEFAULT_IMAGE_MODELS.get(s["provider"], "")


def is_ready(s: dict[str, Any] | None = None) -> bool:
    """Set up, and nothing known to be wrong with it (see ai_models)."""
    s = s or load_image_settings()
    return is_configured(s) and not s.get("problem")


def is_configured(s: dict[str, Any]) -> bool:
    return bool(s["provider"] and s["api_key"] and model_for(s))


def public_image_settings(s: dict[str, Any]) -> dict[str, Any]:
    """Never carries the key, only whether there is one and its last 4 characters."""
    key = s["api_key"]
    return {
        "provider": s["provider"],
        "model": s["model"],
        "defaultModel": DEFAULT_IMAGE_MODELS.get(s["provider"], ""),
        "style": s["style"],
        "defaultStyle": DEFAULT_IMAGE_STYLE,
        "has_key": bool(key),
        "key_last4": key[-4:] if key else "",
        "uses_text_key": s["borrowed_key"],
        "ready": is_ready(s),
        "problem": s.get("problem") or "" if is_configured(s) else "",
        "providers": list(IMAGE_PROVIDERS),
        "defaultModels": DEFAULT_IMAGE_MODELS,
    }


def save_image_settings(provider: str, model: str, style: str | None, api_key: str | None, clear_key: bool) -> None:
    """provider '' turns it off. A saved key only ever goes to the provider it was entered for."""
    with get_db() as db:
        db.execute("INSERT OR IGNORE INTO ai_settings (id) VALUES (1)")
        row = db.execute("SELECT image_provider, image_key_enc, image_style FROM ai_settings WHERE id = 1").fetchone()
        enc = row["image_key_enc"]
        if (row["image_provider"] or "") != provider:
            enc = None
        if clear_key or not provider:
            enc = None
        elif api_key and api_key.strip():
            enc = ai.encrypt_key(api_key.strip())
        new_style = row["image_style"] if style is None else style
        db.execute(
            "UPDATE ai_settings SET image_provider = ?, image_model = ?, image_key_enc = ?, image_style = ?, updated_at = ?, image_problem = NULL WHERE id = 1",
            (provider or None, model, enc, new_style, time.time()),
        )


# --- prompt and provider calls ----------------------------------------------------------------------------------


def _clip(value: Any, n: int) -> str:
    return " ".join(str(value or "").split())[:n]


def build_prompt(kind: str, key: str, extra: str = "", style: str | None = None, meta: dict[str, Any] | None = None) -> str:
    """The text sent to the image model for a card or a collection, plus the style and the admin's extra words."""
    style = (style if style is not None else load_image_settings()["style"]).strip()
    if kind in ("card", "draft"):
        if kind == "card":
            card = get_card_by_slug(key)
            if card is None:
                raise ImageGenError("Card not found", 404)
            meta = card.get("card") or {}
        meta = meta or {}  # a draft has no card yet: its details come with the request
        lines = ["Cover art for a children's audiobook."]
        for label, field in (("Title", "Title"), ("Author", "Author"), ("Category", "Category"), ("Language", "Languages")):
            if _clip(meta.get(field), 200):
                lines.append(f"{label}: {_clip(meta.get(field), 200)}")
        if _clip(meta.get("Description"), 1200):
            lines.append(f"Description: {_clip(meta.get('Description'), 1200)}")
    else:
        cards = build_library()
        with get_db() as db:
            col = store.find(db, cards, key)
        if col is None:
            raise ImageGenError("Collection not found", 404)
        by_slug = {c["slug"]: c for c in cards}
        titles = [_clip((by_slug[s].get("card") or {}).get("Title"), 80) for s in col["slugs"][:12] if s in by_slug]
        lines = ["Cover art for a collection of children's audiobooks.", f"Collection name: {_clip(col['name'], 100)}"]
        if titles:
            lines.append("Books in it: " + "; ".join(t for t in titles if t))
    if style:
        lines.append(f"Style: {style}")
    if _clip(extra, MAX_EXTRA):
        lines.append(f"Also: {_clip(extra, MAX_EXTRA)}")
    return "\n".join(lines)


def _decode(b64: Any) -> bytes:
    try:
        return base64.b64decode(b64 or "", validate=False)
    except (binascii.Error, ValueError, TypeError):
        raise ai.AIError("The image service sent an unreadable picture") from None


def _call_openai(s: dict[str, Any], prompt: str, square: bool = False) -> bytes:
    model = model_for(s)
    body: dict[str, Any] = {"model": model, "prompt": prompt, "n": 1, "size": "1024x1024" if square else "1024x1536"}
    if model.startswith("dall-e"):
        body["response_format"] = "b64_json"
        body["size"] = "1024x1792" if model == "dall-e-3" and not square else "1024x1024"
    out = ai._request(
        f"{ai.BASE_URLS['openai']}/images/generations", {"Authorization": f"Bearer {s['api_key']}"}, body, timeout=IMAGE_TIMEOUT
    )
    item = (out.get("data") or [{}])[0]
    if not item.get("b64_json"):
        raise ai.AIError(NO_PICTURE.format(model=model))
    return _decode(item["b64_json"])


def _call_gemini(s: dict[str, Any], prompt: str, square: bool = False) -> bytes:
    model = model_for(s)
    if not _MODEL_NAME.fullmatch(model):
        raise ai.AIError("That model name is not valid")
    out = ai._request(
        f"{ai.BASE_URLS['gemini']}/models/{model}:generateContent",
        {"x-goog-api-key": s["api_key"]},
        {
            "contents": [{"role": "user", "parts": [{"text": prompt}]}],
            "generationConfig": {"responseModalities": ["IMAGE"], "imageConfig": {"aspectRatio": "1:1" if square else "2:3"}},
        },
        timeout=IMAGE_TIMEOUT,
    )
    parts = ((out.get("candidates") or [{}])[0].get("content") or {}).get("parts") or []
    for part in parts:
        inline = part.get("inlineData") or part.get("inline_data") or {}
        if inline.get("data") and not part.get("thought"):  # a thinking model may send its sketches too
            return _decode(inline["data"])
    raise ai.AIError(NO_PICTURE.format(model=model))


def _need_ready(s: dict[str, Any]) -> None:
    if not is_ready(s):
        raise ImageGenError((s.get("problem") if is_configured(s) else "") or "Set up picture making in the AI settings first")


def _provider_picture(prompt: str, s: dict[str, Any], square: bool, finish: Callable[[bytes], Any]) -> Any:
    """Asks the configured provider and runs `finish` on what it sent. Raises ImageGenError."""
    _need_ready(s)
    try:
        call = _call_openai if s["provider"] == "openai" else _call_gemini
        return finish(call(s, prompt, square))
    except ai.AIError as exc:
        raise ImageGenError(ai_models.explain(exc, s["provider"], model_for(s), "pictures", s["api_key"]), 502) from None
    except (UploadError, OSError, ValueError):
        raise ImageGenError("The image service sent something that is not a usable picture", 502) from None


@contextmanager
def _one_at_a_time() -> Iterator[None]:
    """One picture at a time per server, and counted in the hourly limit. Raises ImageGenError."""
    if not _busy.acquire(blocking=False):
        raise ImageGenError("A picture is already being made. Try again in a minute.", 429)
    try:
        try:
            ratelimit._take([("art-generate", GENERATE_LIMIT_PER_HOUR, ratelimit.WINDOW_HOUR)])
        except HTTPException as exc:
            raise ImageGenError(str(exc.detail), 429) from None
        yield
    finally:
        _busy.release()


def make_test_picture(s: dict[str, Any]) -> None:
    """Asks for one small picture and throws it away. Runs despite a known problem, since an answer is the proof that
    it is gone. Raises ImageGenError."""
    with _one_at_a_time():
        _provider_picture("A simple drawing of a yellow star on a blue background. No text.", {**s, "problem": ""}, True, clean_upload)


def generate_image(prompt: str, s: dict[str, Any] | None = None) -> bytes:
    """Card art JPEG (CARD_SIZE) from the configured provider. Raises ImageGenError."""
    return _provider_picture(prompt, s or load_image_settings(), False, compose_upload_art)


def _as_icon(raw: bytes) -> bytes:
    """A provider picture as a track icon: the middle square, 16x16, at most 16 colours."""
    img = Image.open(io.BytesIO(clean_upload(raw))).convert("RGB")
    side = min(img.size)
    left, top = (img.width - side) // 2, (img.height - side) // 2
    img = img.crop((left, top, left + side, top + side)).resize(icon_store.TRACK_ICON_SIZE, Image.Resampling.BOX)
    out = io.BytesIO()
    img.quantize(colors=16, dither=Image.Dither.NONE).save(out, "PNG")
    return out.getvalue()


def generate_icon(title: str) -> str:
    """Draws a track icon for a track name and stores it; returns its icon id. One picture at a time per server, and
    within the same hourly limit as card pictures. Raises ImageGenError."""
    s = load_image_settings()
    _need_ready(s)
    prompt = (
        f"A 16x16 pixel art icon for a children's audiobook track named \"{_clip(title, 200)}\". "
        "One simple object, few bright colours, plain black background. No text and no border."
    )
    with _one_at_a_time():
        png = _provider_picture(prompt, s, True, _as_icon)
    return icon_store.store_png(png)


# --- preview files ----------------------------------------------------------------------------------------------


def preview_dir() -> Path:
    return CACHE_DIR / "art-previews"


def valid_preview_id(preview_id: str) -> bool:
    return bool(_PREVIEW_ID.fullmatch(preview_id or ""))


def sweep_previews() -> None:
    cutoff = time.time() - PREVIEW_TTL
    if not preview_dir().is_dir():
        return
    for path in preview_dir().iterdir():
        try:
            if path.stat().st_mtime < cutoff:
                path.unlink(missing_ok=True)
        except OSError:
            pass


def _preview_files(preview_id: str) -> tuple[Path, Path]:
    return preview_dir() / f"{preview_id}.jpg", preview_dir() / f"{preview_id}.json"


def preview_url(preview_id: str) -> str:
    return f"/api/admin/art-previews/{preview_id}.jpg"


def preview_path(preview_id: str) -> Path | None:
    """The preview picture, or None when the id is malformed, unknown or older than an hour."""
    if not valid_preview_id(preview_id):
        return None
    jpg, _ = _preview_files(preview_id)
    try:
        if jpg.is_file() and time.time() - jpg.stat().st_mtime <= PREVIEW_TTL:
            return jpg
    except OSError:
        pass
    return None


def generate_preview(kind: str, key: str, extra: str = "", meta: dict[str, Any] | None = None) -> tuple[str, Path]:
    """Makes a picture for a card (kind 'card', key = slug), a collection (kind 'collection', key = collection key) or a
    card still being made (kind 'draft', key = draft id, its details in `meta`)
    and keeps it as a preview for an hour, tied to that target. Returns (preview id, file path).
    One at a time per server. Raises ImageGenError."""
    if kind not in ("card", "collection", "draft"):
        raise ValueError("kind must be 'card', 'collection' or 'draft'")
    s = load_image_settings()
    _need_ready(s)
    prompt = build_prompt(kind, key, extra, s["style"], meta)
    with _one_at_a_time():
        jpeg = generate_image(prompt, s)
    sweep_previews()
    preview_id = secrets.token_urlsafe(16)
    jpg, meta = _preview_files(preview_id)
    jpg.parent.mkdir(parents=True, exist_ok=True)
    jpg.write_bytes(jpeg)
    meta.write_text(json.dumps({"kind": kind, "key": key}))
    return preview_id, jpg


def take_preview(preview_id: str, kind: str, key: str) -> bytes:
    """The preview's picture if it is valid, fresh and made for this very target. Raises ImageGenError (404)."""
    gone = ImageGenError("That picture has expired. Make a new one.", 404)
    path = preview_path(preview_id)
    if path is None:
        raise gone
    try:
        target = json.loads(_preview_files(preview_id)[1].read_text())
        data = path.read_bytes()
    except (OSError, ValueError):
        raise gone from None
    if target.get("kind") != kind or target.get("key") != key:
        raise gone
    return data


def discard_preview(preview_id: str) -> None:
    if valid_preview_id(preview_id):
        for path in _preview_files(preview_id):
            path.unlink(missing_ok=True)


# --- saving art (shared by the upload routes, apply and the MCP tools) ------------------------------------------


def save_card_art(
    slug: str, jpeg: bytes, user: dict[str, Any], client: str = "Web", source: str | None = None, needs_fix: bool = False
) -> dict[str, Any]:
    """Stores card-sized JPEG bytes as the card's picture (Audiobookshelf card or archive card) and returns the card.
    `needs_fix` says the picture the admin sent was not card-shaped (kept as a hidden flag on Audiobookshelf cards).
    Raises LookupError when there is no such card."""
    with get_db() as db:
        is_abs = abs_cards.get_row(db, slug) is not None
    if not is_abs and get_card_by_slug(slug) is None:
        raise LookupError("Card not found")
    with get_db() as db:
        if is_abs:
            abs_cards.set_custom_art(db, slug, jpeg, needs_fix)
        else:
            card_overrides.set_art(db, slug, jpeg)
    log_activity(
        "card_art_set",
        user_id=user["id"],
        username=user["username"],
        card_slug=slug,
        client_name=client,
        details={"source": source} if source else {},
    )
    return get_card_by_slug(slug)


def save_collection_art(key: str, jpeg: bytes, user: dict[str, Any], client: str = "Web", source: str | None = None) -> dict[str, Any]:
    """Stores card-sized JPEG bytes as the collection's picture. Returns {key, coverUrl, customArt}.
    Raises LookupError when there is no such collection."""
    cards = build_library()
    with get_db() as db:
        col = store.find(db, cards, key)
        if not col:
            raise LookupError("Collection not found")
        row_id = store.materialize(db, col)  # an automatic collection is stored first, so it has somewhere to keep the picture
        name = store.set_art(db, row_id, jpeg)
    log_activity(
        "collection_art_set",
        user_id=user["id"],
        username=user["username"],
        client_name=client,
        details={"name": col["name"], **({"source": source} if source else {})},
    )
    from .thumbnails import collection_thumb_url

    return {"key": str(row_id), "coverUrl": store.art_url(name), "thumbUrl": collection_thumb_url(row_id, name), "customArt": True}


def apply_preview(kind: str, key: str, preview_id: str, user: dict[str, Any], client: str = "Web") -> dict[str, Any]:
    """Saves a preview as the target's art, then deletes it. Raises ImageGenError (expired, wrong target, unknown
    target)."""
    with _apply_lock:  # take and discard as one step, so applying twice at once saves once
        jpeg = take_preview(preview_id, kind, key)
        try:
            out = save_card_art(key, jpeg, user, client, "ai", False) if kind == "card" else save_collection_art(key, jpeg, user, client, "ai")
        except LookupError as exc:
            raise ImageGenError(str(exc), 404) from None
        discard_preview(preview_id)
    return {"card": out} if kind == "card" else out
