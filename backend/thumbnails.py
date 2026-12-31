"""Scaled-down WebP card and collection cover thumbnails kept under DATA_DIR/metadata/thumbnails.

Originals stay untouched in CACHE_DIR, DATA_DIR/card_art, DATA_DIR/collection_art and .7z exports; browsing grids
and lists fetch these ~15-30 KiB thumbnails so the UI stays fast, while the info view and card exports serve full-res.
"""
from __future__ import annotations

import asyncio
import hashlib
import io
import os
import re
import tempfile
import threading
import urllib.parse
import warnings
from pathlib import Path
from typing import Any

from PIL import Image, ImageOps, UnidentifiedImageError

from . import card_overrides, collection_store
from . import db as dbmod

THUMB_WIDTH = 360
THUMB_HEIGHT = 570  # exact 638:1011 card aspect ratio
THUMB_QUALITY = 82
# Refuse decompression bombs: ~40 megapixels is far above any cover picture.
MAX_PIXELS = 40_000_000

_LOCKS_GUARD = threading.Lock()
_KEY_LOCKS: dict[str, threading.Lock] = {}


def thumb_dir() -> Path:
    return dbmod.DATA_DIR / "metadata" / "thumbnails"


def _safe_part(key: str) -> str:
    return re.sub(r"[^a-z0-9._-]+", "-", str(key).lower()).strip("-.")[:64] or "item"


def _key_lock(prefix: str) -> threading.Lock:
    with _LOCKS_GUARD:
        lock = _KEY_LOCKS.get(prefix)
        if lock is None:
            lock = threading.Lock()
            _KEY_LOCKS[prefix] = lock
        return lock


def cover_file_for_url(url: str | None) -> Path | None:
    """The full-resolution image file behind a coverUrl, or None."""
    if not url:
        return None
    if url.startswith("/api/card-art/"):
        return card_overrides.art_path(url.rsplit("/", 1)[1])
    if url.startswith("/api/collection-art/"):
        return collection_store.art_path(url.rsplit("/", 1)[1])
    if url.startswith("/cache/"):
        from .routes_library import cache_image

        return cache_image(url[len("/cache/") :])
    return None


def thumb_version(kind: str, key: str, source_path: Path) -> str | None:
    """Short content version derived from the source file's mtime_ns and size, or None when missing."""
    try:
        st = source_path.stat()
    except OSError:
        return None
    digest = hashlib.sha1(f"{kind}:{key}:{st.st_mtime_ns}:{st.st_size}".encode("utf-8")).hexdigest()
    return digest[:10]


def card_thumb_url(slug: str, cover_url: str | None) -> str | None:
    src = cover_file_for_url(cover_url)
    if not src:
        return None
    ver = thumb_version("card", slug, src)
    return f"/api/thumbnails/cards/{urllib.parse.quote(slug, safe='')}?v={ver}" if ver else None


def collection_thumb_url(col_id: int | str, art_name: str | None) -> str | None:
    if not art_name:
        return None
    src = collection_store.art_path(art_name)
    if not src:
        return None
    ver = thumb_version("col", str(col_id), src)
    return f"/api/thumbnails/collections/{urllib.parse.quote(str(col_id), safe='')}?v={ver}" if ver else None


def _render_thumb(source_path: Path) -> bytes:
    with warnings.catch_warnings():
        warnings.simplefilter("error", Image.DecompressionBombWarning)
        with Image.open(source_path) as src:
            if src.width * src.height > MAX_PIXELS:
                raise ValueError("Source image is too large")
            src.load()
            img = ImageOps.exif_transpose(src)
        if img.mode in ("RGBA", "LA", "P"):
            rgba = img.convert("RGBA")
            flat = Image.new("RGB", rgba.size, (255, 255, 255))
            flat.paste(rgba, mask=rgba.split()[3])
            img = flat
        else:
            img = img.convert("RGB")
        fitted = ImageOps.fit(img, (THUMB_WIDTH, THUMB_HEIGHT), Image.Resampling.LANCZOS, centering=(0.5, 0.5))
    out = io.BytesIO()
    fitted.save(out, "WEBP", quality=THUMB_QUALITY, method=4)
    return out.getvalue()


def ensure_thumb(kind: str, key: str, source_path: Path) -> Path | None:
    """Returns the thumbnail file in DATA_DIR/metadata/thumbnails, generating it atomically if missing.
    Stale thumbnails for the same (kind, key) are removed whenever a new version is written."""
    ver = thumb_version(kind, key, source_path)
    if not ver:
        return None
    prefix = f"{kind}-{_safe_part(key)}"
    folder = thumb_dir()
    target = folder / f"{prefix}-{ver}.webp"
    if target.is_file():
        return target

    with _key_lock(prefix):
        if target.is_file():
            return target
        try:
            data = _render_thumb(source_path)
        except (UnidentifiedImageError, OSError, ValueError, SyntaxError, Image.DecompressionBombError, Image.DecompressionBombWarning):
            return None
        folder.mkdir(parents=True, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=folder, prefix=".tmp-", suffix=".webp")
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
            os.replace(tmp, target)
        except BaseException:
            Path(tmp).unlink(missing_ok=True)
            raise
        for old in folder.glob(f"{prefix}-*.webp"):
            if old != target:
                old.unlink(missing_ok=True)
        return target


def delete_thumb(kind: str, key: str) -> None:
    prefix = f"{kind}-{_safe_part(key)}"
    folder = thumb_dir()
    if not folder.is_dir():
        return
    for old in folder.glob(f"{prefix}-*.webp"):
        old.unlink(missing_ok=True)


def attach_card_thumb(card: dict[str, Any]) -> dict[str, Any]:
    thumb = card_thumb_url(card["slug"], card.get("coverUrl"))
    if thumb is None and "thumbUrl" not in card:
        return card
    return {**card, "thumbUrl": thumb}


def attach_cards_thumb(cards: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [attach_card_thumb(c) for c in cards]


def warmup_sync() -> int:
    """Pre-generates thumbnails for all current cards and custom collection covers."""
    from .archives import build_library

    made = 0
    for card in build_library():
        src = cover_file_for_url(card.get("coverUrl"))
        if src and ensure_thumb("card", card["slug"], src):
            made += 1
    try:
        with dbmod.get_db() as db:
            rows = db.execute("SELECT id, art FROM collections WHERE art IS NOT NULL").fetchall()
    except Exception:
        rows = []
    for row in rows:
        src = collection_store.art_path(row["art"])
        if src and ensure_thumb("col", str(row["id"]), src):
            made += 1
    return made


async def warmup_async() -> None:
    try:
        await asyncio.to_thread(warmup_sync)
    except Exception as exc:
        print(f"[warn] Thumbnail warmup error: {exc}")
