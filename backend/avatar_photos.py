"""Profile photos: a square 256x256 WebP per user, stored at DATA_DIR/avatars/<user_id>.webp.

Uploads are checked and re-encoded with Pillow, so whatever is stored is a plain image the server made itself:
EXIF (location, camera) is dropped, and anything that is not a JPEG, PNG or WebP picture is refused.
"""
from __future__ import annotations

import io
import os
import re
import tempfile
from pathlib import Path

from PIL import Image, ImageOps, UnidentifiedImageError

from . import db as dbmod

MAX_BYTES = 5 * 1024 * 1024
SIZE = 256
ALLOWED_FORMATS = {"JPEG", "PNG", "WEBP"}
# Refuse decompression bombs: ~40 megapixels is far above any phone photo and still cheap to decode.
Image.MAX_IMAGE_PIXELS = 40_000_000

_SAFE_ID = re.compile(r"^[A-Za-z0-9_-]+$")


class AvatarError(ValueError):
    """The upload is not an acceptable picture (the message is safe to show)."""


def avatar_dir() -> Path:
    return dbmod.DATA_DIR / "avatars"


def avatar_path(user_id: str) -> Path | None:
    """The photo's path, or None for an id that could not be a user id."""
    if not _SAFE_ID.match(user_id or ""):
        return None
    return avatar_dir() / f"{user_id}.webp"


def avatar_version(user_id: str) -> int | None:
    path = avatar_path(user_id)
    try:
        return int(path.stat().st_mtime) if path else None
    except OSError:
        return None


def avatar_url(user_id: str) -> str | None:
    """`/api/avatars/<id>?v=<mtime>` when the user has a photo (the version busts caches on change), else None."""
    version = avatar_version(user_id)
    return None if version is None else f"/api/avatars/{user_id}?v={version}"


def family_avatar_url(user_id: str) -> str | None:
    """The same photo for the Who's listening screen, which only holds a family-device token."""
    version = avatar_version(user_id)
    return None if version is None else f"/api/auth/family-device/avatars/{user_id}?v={version}"


def process(raw: bytes) -> bytes:
    """Validate an upload and return the stored form: EXIF applied then dropped, centre-cropped, 256x256 WebP."""
    if not raw:
        raise AvatarError("Empty file")
    if len(raw) > MAX_BYTES:
        raise AvatarError("Picture is too big (5 MB at most)")
    try:
        with Image.open(io.BytesIO(raw)) as src:
            if src.format not in ALLOWED_FORMATS:
                raise AvatarError("Use a JPEG, PNG or WebP picture")
            src.load()
            img = ImageOps.exif_transpose(src)
            img = img.convert("RGBA" if "A" in img.getbands() or img.mode == "P" else "RGB")
            img = ImageOps.fit(img, (SIZE, SIZE), Image.LANCZOS, centering=(0.5, 0.5))
    except AvatarError:
        raise
    except (UnidentifiedImageError, OSError, ValueError, SyntaxError, Image.DecompressionBombError, Image.DecompressionBombWarning):
        raise AvatarError("That is not a usable picture") from None
    out = io.BytesIO()
    img.save(out, "WEBP", quality=85, method=4)  # no exif/icc passed: metadata is not carried over
    return out.getvalue()


def save_avatar(user_id: str, raw: bytes) -> None:
    """Process and store a photo; nothing is written when the picture is refused. Replaces any old one atomically."""
    data = process(raw)
    path = avatar_path(user_id)
    if path is None:
        raise AvatarError("Bad user")
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=".tmp-", suffix=".webp")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
        os.replace(tmp, path)
    except BaseException:
        Path(tmp).unlink(missing_ok=True)
        raise


def delete_avatar(user_id: str) -> None:
    path = avatar_path(user_id)
    if path:
        path.unlink(missing_ok=True)
