from __future__ import annotations

import asyncio
import contextvars
import io
import json
import logging
import math
import re
import shutil
import time
import unicodedata
import urllib.parse
import uuid
from datetime import datetime
from pathlib import Path
from typing import Any, Callable

import httpx
from PIL import Image

from . import abs_export, abs_import, archives, audio_prep, cards_create, sharing, sources, submissions
from . import db as dbmod
from .abs_export import archive_file_name, iso_time, sanitize_name
from .db import get_db, log_activity
from .nfc_links import own_book_slug

JOB_KIND = "original"
MAX_LINK = 2048
MAX_MEDIA_URL = 8192
PAGE_MAX = 8 * 1024 ** 2
PICTURE_MAX = 10 * 1024 ** 2
COVER_PIXELS = 40_000_000
ICON_PIXELS = 1024 * 1024
FILE_MAX = sources.FILE_MAX
TOTAL_MAX = cards_create.MAX_DRAFT_BYTES
FILE_SECONDS = 15 * 60
PICTURE_SECONDS = 60
ATTEMPTS = 3
RETRY_DELAY = 2.0
NAME_BYTES = 150
SHORT_SHARE = 0.9
SHORT_SECONDS = 5

SHARE_HOSTS = ("share.yoto.co", "www.share.yoto.co")
SHORT_HOSTS = ("yoto.io", "www.yoto.io")
MEDIA_DOMAINS = ("yotoplay.com", "yoto.co", "yoto.io")

AUDIO_TYPES = {
    "audio/mpeg": ".mp3", "audio/mp4": ".m4a", "audio/x-m4a": ".m4a", "audio/aac": ".aac", "audio/ogg": ".ogg",
    "audio/opus": ".opus", "audio/flac": ".flac", "audio/wav": ".wav",
}

BAD_LINK = "That is not a card link. Hold an original card to the phone, or paste the whole link from the card."
STALE_LINK = "That card link isn't valid. Hold the card to the phone and try again."
UNREADABLE = "The card's page could not be read"
EXISTS = "That card is already in your library"

_CARD_ID = re.compile(r"[A-Za-z0-9_\-]{5}")
_NEXT_DATA = re.compile(
    r"""<script\b[^>]*\bid\s*=\s*(?:"__NEXT_DATA__"|'__NEXT_DATA__')[^>]*>(.*?)</script\s*>""", re.I | re.S
)

_links: dict[str, str] = {}


class OriginalCardError(Exception):
    def __init__(self, message: str, status: int = 400) -> None:
        super().__init__(message)
        self.status = status


class _Cancelled(Exception):
    pass


class _Transient(Exception):
    pass


_private = contextvars.ContextVar("original_card_request", default=False)


def _quiet(_record: logging.LogRecord) -> bool:
    return not _private.get()


for _name in ("httpx", "httpcore.connection", "httpcore.http11", "httpcore.http2", "httpcore.proxy"):
    logging.getLogger(_name).addFilter(_quiet)


def _split_card_link(link: str) -> tuple[str, str] | None:
    if len(link) > MAX_LINK or link[:8].lower() != "https://":
        return None
    rest = link[8:]
    end = next((i for i, c in enumerate(rest) if c in "/?#"), -1)
    if end < 0 or rest[end] != "/":
        return None
    host = rest[:end].lower().removesuffix(":443")
    path, _, query = rest[end:].split("#", 1)[0].partition("?")
    if host in SHARE_HOSTS and path.startswith("/p/"):
        card_id = path[3:]
    elif host in SHORT_HOSTS:
        card_id = path[1:]
    else:
        return None
    return (card_id, query) if _CARD_ID.fullmatch(card_id) else None


def card_id_from_link(link: str) -> str:
    parts = _split_card_link(link)
    if not parts or not parts[1]:
        raise OriginalCardError(BAD_LINK)
    return parts[0]


def _page_check(card_id: str) -> Callable[[str], urllib.parse.SplitResult]:
    def check(url: str) -> urllib.parse.SplitResult:
        parts = _split_card_link(url)
        if not parts or parts[0] != card_id:
            raise sources.SourceError("That address is not allowed", 400)
        return urllib.parse.urlsplit(url)

    return check


def check_media(url: str) -> urllib.parse.SplitResult:
    refused = sources.SourceError("That address is not allowed", 400)
    try:
        parts = urllib.parse.urlsplit(url)
        port = parts.port
    except ValueError:
        raise refused from None
    if len(url) > MAX_MEDIA_URL or parts.scheme != "https" or parts.username or parts.password or port not in (None, 443):
        raise refused
    host = (parts.hostname or "").rstrip(".")
    if not any(host == d or host.endswith("." + d) for d in MEDIA_DOMAINS):
        print(f"[warn] Original card: media host not allowed: {host[:100]!r}")
        raise refused
    return parts


def _client(accept: str) -> httpx.AsyncClient:
    return httpx.AsyncClient(
        timeout=httpx.Timeout(15.0, read=30.0),
        headers={"User-Agent": "Mozilla/5.0", "Accept": accept, "Accept-Encoding": "identity"},
        follow_redirects=False,
        transport=sources._transport,
    )


# ---------------------------------------------------------------------------
# Reading the page (all of it is untrusted)
# ---------------------------------------------------------------------------


def _dict(value: Any) -> dict[str, Any]:
    return value if isinstance(value, dict) else {}


def _text(value: Any, limit: int = 200) -> str:
    """One clean line, or '' for anything that is not text."""
    if not isinstance(value, str):
        return ""
    spaced = "".join(" " if unicodedata.category(c) in ("Cc", "Cf", "Cs", "Zl", "Zp") else c for c in value[: limit * 4])
    return " ".join(spaced.split())[:limit].strip()


def _seconds(value: Any) -> float:
    if isinstance(value, bool):
        return 0.0
    try:
        number = float(value)
    except (TypeError, ValueError, OverflowError):
        return 0.0
    return number if math.isfinite(number) and number > 0 else 0.0


def _date(value: Any) -> str:
    text = _text(value, 40)
    try:
        return iso_time(datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp())
    except (ValueError, OverflowError, OSError):
        return ""


def _picture_url(value: Any) -> str | None:
    if not isinstance(value, str) or not value.startswith("https://"):
        return None
    try:
        check_media(value)
    except sources.SourceError:
        return None
    return value


def parse_page(page: str, card_id: str) -> dict[str, Any]:
    found = _NEXT_DATA.search(page)
    if not found:
        raise OriginalCardError(UNREADABLE)
    try:
        data = json.loads(found.group(1))
    except (ValueError, RecursionError):
        raise OriginalCardError(UNREADABLE) from None
    props = _dict(_dict(_dict(data).get("props")).get("pageProps"))
    if props.get("contentId") not in (None, card_id):
        raise OriginalCardError("That link led to a different card")
    if "card" in props and props["card"] is None:
        raise OriginalCardError(STALE_LINK)
    card = _dict(props.get("card"))
    if not card:
        raise OriginalCardError(UNREADABLE)
    if card.get("cardId") not in (None, "", card_id):
        raise OriginalCardError("That link led to a different card")
    meta = _dict(card.get("metadata"))
    chapters = _dict(card.get("content")).get("chapters")
    tracks: list[dict[str, Any]] = []
    for chapter in chapters if isinstance(chapters, list) else []:
        listed = _dict(chapter).get("tracks")
        if not isinstance(listed, list) or not listed:
            raise OriginalCardError("Part of this card has no audio on its page, so nothing was added")
        chapter_icon = _dict(chapter.get("display")).get("icon16x16")
        for track in listed:
            if not isinstance(track, dict):
                raise OriginalCardError(UNREADABLE)
            if _text(track.get("type")).lower() == "stream":
                raise OriginalCardError("This card plays a stream, which cannot be saved")
            url = track.get("trackUrl")
            if not isinstance(url, str) or not url.startswith("https://"):
                raise OriginalCardError("A track on this card has nothing to download, so nothing was added")
            tracks.append(
                {
                    "url": url,
                    "title": _text(track.get("title")) or _text(chapter.get("title")) or f"Track {len(tracks) + 1}",
                    "duration": _seconds(track.get("duration")),
                    "icon": _dict(track.get("display")).get("icon16x16") or chapter_icon,
                }
            )
            if len(tracks) > cards_create.MAX_CARD_TRACKS:
                raise OriginalCardError(f"This card has too many tracks (at most {cards_create.MAX_CARD_TRACKS})")
    if not tracks:
        raise OriginalCardError("This card has no audio to download")
    for track in tracks:
        try:
            check_media(track["url"])
        except sources.SourceError:
            raise OriginalCardError("This card's audio is somewhere Lantern doesn't download from, so nothing was added") from None
        track["icon"] = _picture_url(track["icon"])
    languages = meta.get("languages")
    return {
        "title": _text(card.get("title")) or _text(meta.get("title")) or "Untitled",
        "author": _text(meta.get("author")),
        "description": _text(meta.get("description"), 2000),
        "category": _text(meta.get("category"), 40),
        "language": ", ".join(filter(None, (_text(v, 50) for v in (languages if isinstance(languages, list) else [])[:5]))),
        "age": "",
        "createdAt": _date(card.get("createdAt")),
        "updatedAt": _date(card.get("updatedAt")),
        "cover": _picture_url(_dict(meta.get("cover")).get("imageL")),
        "tracks": tracks,
    }


async def _read_page(link: str, card_id: str) -> dict[str, Any]:
    async with _client("text/html") as client:
        try:
            async with sources.fetch(client, link, check=_page_check(card_id)) as response:
                if response.status_code != 200:
                    raise OriginalCardError(f"The card's page answered with an error ({response.status_code}). {STALE_LINK}")
                raw = await sources._read_capped(response, PAGE_MAX)
        except (httpx.HTTPError, httpx.InvalidURL, ValueError):
            raise OriginalCardError("The card's page could not be reached") from None
    return parse_page(raw.decode("utf-8", errors="replace"), card_id)


def _looks_like_audio(head: bytes) -> bool:
    if head.startswith((b"ID3", b"OggS", b"fLaC")) or head[4:8] == b"ftyp":
        return True
    if head.startswith(b"RIFF") and head[8:12] == b"WAVE":
        return True
    return len(head) > 1 and head[0] == 0xFF and head[1] & 0xE0 == 0xE0


async def _stream(client: httpx.AsyncClient, url: str, target: Path, budget: int, cancelled: Callable[[], bool]) -> str:
    size = 0
    try:
        async with sources.fetch(client, url, check=check_media) as response:
            if response.status_code >= 500:
                raise _Transient
            if response.status_code != 200:
                raise OriginalCardError(f"A track could not be downloaded ({response.status_code})")
            kind = response.headers.get("content-type", "").split(";")[0].strip().lower()
            if kind not in AUDIO_TYPES and kind != "application/octet-stream":
                raise OriginalCardError("A track is not audio that can be saved")
            declared = sources._int(response.headers.get("content-length"))
            if declared is not None and declared > min(FILE_MAX, budget):
                raise OriginalCardError("This card's audio is too large to save")
            with target.open("wb") as out:
                async for chunk in response.aiter_bytes(256 * 1024):
                    size += len(chunk)
                    if size > FILE_MAX or size > budget:
                        raise OriginalCardError("This card's audio is too large to save")
                    if cancelled():
                        raise _Cancelled
                    out.write(chunk)
            if declared is not None and not response.headers.get("content-encoding") and size < declared:
                raise _Transient
    except httpx.HTTPError:
        raise _Transient from None
    except sources.SourceError as exc:
        if exc.status >= 500:
            raise _Transient from None
        raise OriginalCardError("A track's address is not one Lantern can download from") from None
    return kind


async def _download_track(client: httpx.AsyncClient, url: str, target: Path, budget: int, cancelled: Callable[[], bool]) -> str:
    for attempt in range(1, ATTEMPTS + 1):
        if cancelled():
            raise _Cancelled
        try:
            return await asyncio.wait_for(_stream(client, url, target, budget, cancelled), FILE_SECONDS)
        except asyncio.TimeoutError:
            raise OriginalCardError("A track took too long to download") from None
        except _Transient:
            if attempt < ATTEMPTS:
                await asyncio.sleep(RETRY_DELAY * attempt)
    raise OriginalCardError("A track could not be downloaded, so nothing was added. Try again.")


def _check_audio(path: Path, kind: str, expected: float) -> tuple[str, float]:
    not_audio = OriginalCardError("A track is not audio that can be saved")
    with path.open("rb") as f:
        if not _looks_like_audio(f.read(16)):
            raise not_audio
    try:
        info = audio_prep.probe(path)
    except audio_prep.AudioPrepError:
        raise not_audio from None
    ext = AUDIO_TYPES.get(kind) or abs_export._FORMAT_EXT.get(info["format"])
    if not ext:
        raise not_audio
    duration = info["duration"]
    if expected and duration < expected * SHORT_SHARE and expected - duration > SHORT_SECONDS:
        raise OriginalCardError("A track came out much shorter than the card says (a preview, or cut off), so nothing was added")
    return ext, duration


async def _picture_bytes(client: httpx.AsyncClient, url: str) -> bytes | None:
    async with sources.fetch(client, url, check=check_media) as response:
        if response.status_code != 200:
            return None
        return await sources._read_capped(response, PICTURE_MAX)


def _reencode(raw: bytes, max_pixels: int, icon: bool) -> tuple[bytes, str] | None:
    try:
        with Image.open(io.BytesIO(raw), formats=("PNG", "JPEG", "WEBP", "GIF")) as image:
            if image.width * image.height > max_pixels:
                return None
            as_png = icon or image.format == "PNG"
            out = io.BytesIO()
            image.convert("RGBA" if as_png else "RGB").save(out, "PNG" if as_png else "JPEG")
    except Exception:
        return None
    return out.getvalue(), ".png" if as_png else ".jpg"


async def _picture(client: httpx.AsyncClient, url: str | None, max_pixels: int, icon: bool = False) -> tuple[bytes, str] | None:
    if not url:
        return None
    try:
        raw = await asyncio.wait_for(_picture_bytes(client, url), PICTURE_SECONDS)
    except Exception:
        return None
    return await asyncio.to_thread(_reencode, raw, max_pixels, icon) if raw else None


# ---------------------------------------------------------------------------
# The job (abs_import_jobs, kind "original")
# ---------------------------------------------------------------------------


def work_dir() -> Path:
    return dbmod.DATA_DIR / "original_cards"


def cleanup_work() -> None:
    """Called at startup, when no job runs: removes what a stopped server left behind."""
    shutil.rmtree(work_dir(), ignore_errors=True)


def existing_book(card_id: str) -> dict[str, Any] | None:
    """{slug, title} of the card's own book when the library has it. Scans the library."""
    cards = archives.build_library()
    slug = own_book_slug(cards, card_id)
    if slug is None:
        return None
    card = next(c for c in cards if c["slug"] == slug)
    return {"slug": slug, "title": (card.get("card") or {}).get("Title") or ""}


def create_job(db, card_id: str, created_by: str | None, household_id: str | None = None) -> str:
    job_id = uuid.uuid4().hex[:12]
    now = time.time()
    db.execute(
        """INSERT INTO abs_import_jobs (id, kind, source_id, status, total, items_json, households_json, created_by, household_id, created_at, updated_at)
           VALUES (?, ?, '', 'running', 1, ?, '[]', ?, ?, ?, ?)""",
        (job_id, JOB_KIND, json.dumps([{"itemId": card_id}]), created_by, household_id, now, now),
    )
    return job_id


def start_job(job_id: str, link: str) -> None:
    _links[job_id] = link

    async def runner() -> None:
        _private.set(True)
        try:
            await _run(job_id)
        except Exception as exc:
            abs_import._end(job_id, "interrupted", type(exc).__name__)
        finally:
            _links.pop(job_id, None)
            abs_import._cancelled.discard(job_id)
            abs_import._tasks.pop(job_id, None)

    task = asyncio.get_running_loop().create_task(runner())
    abs_import._tasks[job_id] = task
    task.add_done_callback(lambda _t: abs_import._tasks.pop(job_id, None))


def _fit(name: str) -> str:
    """A file name part short enough in bytes for any file system."""
    return name.encode("utf-8")[:NAME_BYTES].decode("utf-8", errors="ignore").strip(" .")


def _store(
    root: Path, card_id: str, plan: dict[str, Any], cancelled: Callable[[], bool], household_id: str | None,
    created_by: str | None,
) -> dict[str, Any]:
    now = time.time()
    tracks = [(n, t["title"], t["seconds"]) for n, t in enumerate(plan["tracks"], 1)]
    cards_create.write_card_files(root, plan, card_id, tracks, now)
    archives.ARCHIVES_DIR.mkdir(parents=True, exist_ok=True)
    final_name = archive_file_name(_fit(plan["category"]) or "audiobooks", _fit(plan["title"]) or "Untitled", card_id)

    def before_move() -> None:
        if existing_book(card_id) or (archives.ARCHIVES_DIR / final_name).exists():
            raise OriginalCardError(EXISTS)

    with get_db() as db:
        mode = submissions.placement(db, household_id, created_by)
    # The book may have reached the library while this one was downloading.
    if mode in ("auto", "ask") and (found := existing_book(card_id)):
        return submissions.already_in_library(household_id or "", created_by or "", card_id, found)
    placed = submissions.add_finished_card(
        root, final_name, card_id, kind="original", title=plan["title"], author=plan["author"], tracks=tracks,
        household_id=household_id, created_by=created_by, cancel=cancelled, before_move=before_move,
    )
    key = "slug" if placed["status"] == "created" else "submissionId"
    return {"status": placed["status"], key: placed[key]}


async def _make(
    job_id: str, card_id: str, link: str, work: Path, result: dict[str, Any], household_id: str | None,
    created_by: str | None,
) -> int:
    def cancelled() -> bool:
        return job_id in abs_import._cancelled

    plan = await _read_page(link, card_id)
    result["title"] = plan["title"]
    tracks = plan["tracks"]
    if household_id and (found := await asyncio.to_thread(existing_book, card_id)):
        if cancelled():
            raise _Cancelled
        with get_db() as db:
            if submissions.placement(db, household_id, created_by) == "off":
                raise submissions.SubmissionError(submissions.OFF_MESSAGE, 403)
        placed = await asyncio.to_thread(submissions.already_in_library, household_id, created_by or "", card_id, found)
        placed.pop("title", None)
        result.update(placed, cardId=card_id)
        return len(tracks)
    total = len(tracks) + 1  # the last step is writing the card
    cards_create._progress(job_id, 0, total)
    incoming = work / "incoming"
    root = work / "pack" / (_fit(sanitize_name(plan["title"]).lstrip("-. ")) or "Untitled")
    audio = root / "audio_files"
    images = root / "images"
    for folder in (incoming, audio, images):
        folder.mkdir(parents=True)

    budget = TOTAL_MAX
    async with _client("*/*") as client:
        for n, track in enumerate(tracks, 1):
            part = incoming / f"{n}.part"
            kind = await _download_track(client, track["url"], part, budget, cancelled)
            budget -= part.stat().st_size
            ext, track["seconds"] = await asyncio.to_thread(_check_audio, part, kind, track["duration"])
            part.replace(audio / f"{n} - {_fit(sanitize_name(track['title'])) or f'Track {n}'}{ext}")
            cards_create._progress(job_id, n)
        cover = await _picture(client, plan["cover"], COVER_PIXELS)
        if cover:
            (images / f"cover_image{cover[1]}").write_bytes(cover[0])
        icons: dict[str, tuple[bytes, str] | None] = {}
        for n, track in enumerate(tracks, 1):
            url = track["icon"]
            if cancelled():
                raise _Cancelled
            if url not in icons:
                icons[url] = await _picture(client, url, ICON_PIXELS, icon=True)
            if icons[url]:
                (images / f"{n}.png").write_bytes(icons[url][0])
    if not any(images.iterdir()):
        images.rmdir()
    placed = await asyncio.to_thread(_store, root, card_id, plan, cancelled, household_id, created_by)
    placed.pop("title", None)
    result.update(placed, cardId=card_id)
    return len(tracks)


async def _run(job_id: str) -> None:
    link = _links.pop(job_id, None)
    with get_db() as db:
        row = abs_import.get_job(db, job_id)
        card_id = json.loads(row["items_json"])[0]["itemId"]
        created_by = row["created_by"]
        household_id = row["household_id"]
    result: dict[str, Any] = {"itemId": card_id, "title": "", "status": "error"}
    work = work_dir() / job_id
    try:
        if not link or job_id in abs_import._cancelled:
            raise _Cancelled
        count = await _make(job_id, card_id, link, work, result, household_id, created_by)
        log_activity("original_card", user_id=created_by, client_name="Web", details={"job": job_id, "card": card_id, "tracks": count})
    except (_Cancelled, audio_prep.Cancelled, abs_export.Cancelled):
        return  # the cancel route already ended the job
    except (OriginalCardError, sources.SourceError, audio_prep.AudioPrepError, submissions.SubmissionError) as exc:
        result["message"] = str(exc)
    except Exception as exc:
        print(f"[warn] Original card {card_id} failed: {type(exc).__name__}")
        result["message"] = "Couldn't add this card"
    finally:
        link = None
        shutil.rmtree(work, ignore_errors=True)
    with get_db() as db:
        row = abs_import.get_job(db, job_id)
        db.execute(
            "UPDATE abs_import_jobs SET results_json = ?, done = ?, total = ?, updated_at = ? WHERE id = ?",
            (json.dumps([result]), row["total"], row["total"], time.time(), job_id),
        )
    abs_import._end(job_id, "done")
