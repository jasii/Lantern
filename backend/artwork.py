"""Card artwork for books that come from another server.

Cards have a portrait shape (CARD_SIZE). A portrait cover fills it; a square or landscape cover is centred and
the rest of the card is a blurred, enlarged copy of the same cover that fades into it. The result is the same
for the same input (no randomness), so refreshing a card does not change its picture.
"""
from __future__ import annotations

import io
import warnings

from starlette.requests import Request
from PIL import Image, ImageChops, ImageEnhance, ImageFilter, ImageOps

CARD_SIZE = (638, 1011)
# Covers at least this narrow (width / height) are cropped to fill the card; a typical book cover is about 0.67.
PORTRAIT_MAX_RATIO = 0.8
PORTRAIT_MIN_RATIO = 0.5
BLUR_RADIUS = 36
DARKEN = 0.72
FEATHER = 28
JPEG_QUALITY = 88
# Pictures an admin uploads or generates keep their own resolution (cropped to the card shape) instead of being
# shrunk to CARD_SIZE, up to this many times CARD_SIZE, and are saved at a higher quality.
UPLOAD_MAX_SCALE = 3
UPLOAD_JPEG_QUALITY = 95
# A picture is flagged as not card-shaped when cropping it to CARD_SIZE's ratio would lose more than this share of its
# width or height.
WRONG_SHAPE_LOSS = 0.10
# A picture bigger than this many pixels is refused before it is decoded (a small file can unpack to gigabytes).
MAX_PIXELS = 40_000_000


def _vertical_fade(size: tuple[int, int], top: int, bottom: int) -> Image.Image:
    """White in the middle, fading to black over `top` / `bottom` pixels at the upper and lower edge."""
    w, h = size
    mask = Image.new("L", size, 255)
    ramp = Image.linear_gradient("L")  # black (top) to white (bottom), 256 x 256
    if top > 0:
        mask.paste(ramp.resize((w, top), Image.Resampling.BILINEAR), (0, 0))
    if bottom > 0:
        flipped = ramp.transpose(Image.Transpose.FLIP_TOP_BOTTOM).resize((w, bottom), Image.Resampling.BILINEAR)
        mask.paste(flipped, (0, h - bottom))
    return mask


def _feather_mask(size: tuple[int, int], top: int, bottom: int, left: int, right: int) -> Image.Image:
    """White in the middle, fading to black over the given number of pixels along each edge."""
    w, h = size
    mask = _vertical_fade(size, top, bottom)
    if left > 0 or right > 0:
        sideways = _vertical_fade((h, w), left, right).transpose(Image.Transpose.TRANSPOSE)
        mask = ImageChops.multiply(mask, sideways)
    return mask


def needs_card_shape_fix(data: bytes) -> bool | None:
    """True when the picture (as it looks after EXIF rotation) is not card-shaped: cropping it to CARD_SIZE's ratio would
    lose more than WRONG_SHAPE_LOSS of its width or height. So 2:3 passes; square, landscape and 3:4 are flagged.
    None when the bytes are not a picture. Only the header is read."""
    try:
        with Image.open(io.BytesIO(data)) as img:
            w, h = img.size
            if img.getexif().get(0x0112) in (5, 6, 7, 8):  # rotated a quarter turn: width and height swap
                w, h = h, w
    except Exception:
        return None
    if w < 1 or h < 1:
        return None
    card = CARD_SIZE[0] / CARD_SIZE[1]
    ratio = w / h
    lost = 1 - card / ratio if ratio > card else 1 - ratio / card
    return lost > WRONG_SHAPE_LOSS


def compose_card_art(data: bytes, keep_size: bool = False) -> bytes:
    """JPEG bytes of a card made from a cover picture. Raises ValueError if it is not a picture.

    The card is CARD_SIZE, or with `keep_size` the card shape at the picture's own resolution (never smaller than
    CARD_SIZE, at most UPLOAD_MAX_SCALE times it)."""
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error", Image.DecompressionBombWarning)
            src = Image.open(io.BytesIO(data))
            if src.width * src.height > MAX_PIXELS:
                raise ValueError("That picture is too large")
            src.load()
    except ValueError:
        raise
    except Exception as exc:  # Pillow raises many kinds for broken files
        raise ValueError("That is not a usable picture") from exc
    src = ImageOps.exif_transpose(src)
    if src.mode in ("RGBA", "LA", "P"):
        rgba = src.convert("RGBA")
        flat = Image.new("RGB", rgba.size, (255, 255, 255))
        flat.paste(rgba, mask=rgba.split()[3])
        src = flat
    else:
        src = src.convert("RGB")
    w, h = src.size
    if w < 1 or h < 1:
        raise ValueError("That is not a usable picture")
    ratio = w / h
    fill = PORTRAIT_MIN_RATIO <= ratio <= PORTRAIT_MAX_RATIO
    scale = 1.0
    if keep_size:
        # Filling crops the picture, so the card is as big as the crop; otherwise the whole picture sits inside.
        native = min(w / CARD_SIZE[0], h / CARD_SIZE[1]) if fill else max(w / CARD_SIZE[0], h / CARD_SIZE[1])
        scale = min(max(native, 1.0), UPLOAD_MAX_SCALE)
    size = (round(CARD_SIZE[0] * scale), round(CARD_SIZE[1] * scale))
    cw, ch = size

    if fill:
        card = ImageOps.fit(src, size, Image.Resampling.LANCZOS)
    else:
        bg = ImageOps.fit(src, size, Image.Resampling.BILINEAR)
        bg = bg.filter(ImageFilter.GaussianBlur(BLUR_RADIUS * scale))
        card = ImageEnhance.Brightness(bg).enhance(DARKEN)
        scale = min(cw / w, ch / h)
        fw, fh = max(1, round(w * scale)), max(1, round(h * scale))
        fg = src.resize((fw, fh), Image.Resampling.LANCZOS)
        x, y = (cw - fw) // 2, (ch - fh) // 2
        feather = round(FEATHER * scale)
        soft = min(feather, fh // 4)
        side = min(feather, fw // 4)
        mask = _feather_mask(
            (fw, fh),
            top=soft if y > 0 else 0,
            bottom=soft if y > 0 else 0,
            left=side if x > 0 else 0,
            right=side if x > 0 else 0,
        )
        card.paste(fg, (x, y), mask)

    out = io.BytesIO()
    card.save(out, "JPEG", quality=UPLOAD_JPEG_QUALITY if keep_size else JPEG_QUALITY)
    return out.getvalue()


# --- Pictures uploaded by an admin ------------------------------------------------------------------------------

# Only these kinds are taken, whatever the file is called or the client says it is (an SVG would run script).
UPLOAD_FORMATS = ("PNG", "JPEG", "WEBP")
MAX_UPLOAD_BYTES = 10 * 1024 * 1024
# Room for the multipart framing around the file in a request body.
FORM_OVERHEAD_BYTES = 64 * 1024


class UploadError(ValueError):
    """A picture that is refused. `status` is the HTTP status the route answers with."""

    def __init__(self, message: str, status: int = 422) -> None:
        super().__init__(message)
        self.status = status


async def read_upload(file) -> bytes:
    """All the bytes of an uploaded file (anything with an async `read`), refusing more than MAX_UPLOAD_BYTES."""
    data = await file.read(MAX_UPLOAD_BYTES + 1)
    if len(data) > MAX_UPLOAD_BYTES:
        raise UploadError("That picture is too large (10 MB at most)", 413)
    return data


async def read_form_upload(request, field: str = "file") -> bytes:
    """The bytes of a multipart upload. A body that says it is bigger than the limit is refused (413) before it is
    read, so a huge upload is never stored by the form parser."""
    declared = request.headers.get("content-length", "")
    if declared.isdigit() and int(declared) > MAX_UPLOAD_BYTES + FORM_OVERHEAD_BYTES:
        raise UploadError("That picture is too large (10 MB at most)", 413)
    # Read the body with a cap whether or not it declared a length (chunked bodies have none), so the form parser
    # never sees more than the limit.
    cap = MAX_UPLOAD_BYTES + FORM_OVERHEAD_BYTES
    body = bytearray()
    async for chunk in request.stream():
        body += chunk
        if len(body) > cap:
            raise UploadError("That picture is too large (10 MB at most)", 413)
    sent = False

    async def receive():
        nonlocal sent
        if sent:
            return {"type": "http.disconnect"}
        sent = True
        return {"type": "http.request", "body": bytes(body), "more_body": False}

    try:
        form = await Request(request.scope, receive).form()
    except Exception:
        raise UploadError("Send a picture in `file`", 422) from None
    upload = form.get(field)
    if not hasattr(upload, "read"):
        raise UploadError("Send a picture in `file`", 422)
    return await read_upload(upload)


def open_upload(data: bytes) -> Image.Image:
    """The decoded picture of an upload, or UploadError. Looks at the bytes, not the name or content type, and takes
    only PNG, JPEG and WebP. Callers re-encode the result (compose_card_art, save_icon_png), which drops the metadata."""
    if not data:
        raise UploadError("No picture was sent")
    if len(data) > MAX_UPLOAD_BYTES:
        raise UploadError("That picture is too large (10 MB at most)", 413)
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error", Image.DecompressionBombWarning)
            img = Image.open(io.BytesIO(data), formats=UPLOAD_FORMATS)
            if img.width < 1 or img.height < 1 or img.width * img.height > MAX_PIXELS:
                raise UploadError("That picture is too large")
            img.load()
    except UploadError:
        raise
    except Exception as exc:  # Pillow raises many kinds for broken or unsupported files
        raise UploadError("Use a PNG, JPEG or WebP picture") from exc
    return img


def clean_upload(data: bytes) -> bytes:
    """The upload as a plain PNG with no metadata, whatever it was. Raises UploadError."""
    img = open_upload(data)
    img = ImageOps.exif_transpose(img)
    out = io.BytesIO()
    img.convert("RGBA").save(out, "PNG")
    return out.getvalue()


def compose_upload_art(data: bytes) -> bytes:
    """Card art (JPEG, card shape at the picture's own resolution, no metadata) from an uploaded picture.
    Raises UploadError."""
    return compose_card_art(clean_upload(data), keep_size=True)
