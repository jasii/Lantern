"""Free audio sources (LibriVox and the Internet Archive): search, and the safe download of one item into a card draft.
Also the safe fetching and the import job that podcasts (podcasts.py) and YouTube (youtube.py) use.

Only public-domain or openly licensed audio is reachable: LibriVox books, and Internet Archive items that are in the
`librivoxaudio` collection or carry a public-domain / Creative Commons license URL. The only other sources are a podcast feed
the server admin names (podcasts.py), with its own address rule, and a YouTube link the server admin pastes, fetched by the
separate helper container (youtube.py); no torrent, library lending or paid / DRM service.

Every request this server makes to the outside goes through `fetch` and nowhere else. For the free sources:
- https only, port 443 only, no user info in the URL;
- the host must be librivox.org, archive.org or a subdomain of them (the Archive's download servers are `*.us.archive.org`);
- the host name must resolve only to public addresses (no private, loopback, link-local or reserved IP);
- redirects are never followed by the HTTP client: `fetch` follows at most 10 itself and applies the same checks to each hop;
- bodies are streamed and cut off at a size cap; JSON answers are capped at 5 MB, pictures at 10 MB, one audio file at 1 GB.

One file that fails does not fail the job: the rest go on, and what failed is kept in the job row (work_json, never shown) for
a retry.

Not covered: a DNS answer that changes between the check and the connection (the check lowers the risk, it is not a pin).
"""
from __future__ import annotations

import asyncio
import html
import ipaddress
import json
import logging
import re
import socket
import time
import urllib.parse
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, AsyncIterator, Callable

import httpx

from . import abs_import, audio_prep, cards_create
from .abs_export import sanitize_name
from .artwork import UploadError
from .db import get_db, log_activity

# httpx logs every address it asks for at INFO, and a podcast feed address can hold a private token.
logging.getLogger("httpx").setLevel(logging.WARNING)

USER_AGENT = "Lantern/1.0 (family audiobook library; free public-domain sources)"
ALLOWED_DOMAINS = ("librivox.org", "archive.org")
MAX_REDIRECTS = 10  # podcast audio often passes through 7 or more tracking services
JSON_MAX = 5 * 1024 ** 2
COVER_MAX = 10 * 1024 ** 2
FILE_MAX = 1024 ** 3
PAGE_SIZE = 20
CACHE_TTL = 300
CACHE_MAX = 100
SOURCES = ("librivox", "archive")
LIBRIVOX_API = "https://librivox.org/api/feed/audiobooks"
ARCHIVE_SEARCH = "https://archive.org/advancedsearch.php"
ARCHIVE_META = "https://archive.org/metadata/"
ARCHIVE_DOWNLOAD = "https://archive.org/download/"
ARCHIVE_COVER = "https://archive.org/services/img/"
AUDIO_TYPES = ("audio/", "application/ogg", "application/octet-stream")  # the last one is checked again by ffprobe
IMAGE_TYPES = ("image/jpeg", "image/png", "image/webp", "image/gif")
FREE_LICENSE = re.compile(r"publicdomain|creativecommons\.org|/zero/", re.I)
ARCHIVE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,99}")
LIBRIVOX_ID = re.compile(r"\d{1,9}")

# Set by tests to a httpx.MockTransport so no request leaves the machine.
_transport: httpx.AsyncBaseTransport | None = None
_cache: dict[str, tuple[float, Any]] = {}


def too_large(size: int) -> SourceError:
    """Why a file of at least `size` bytes was refused: it is too big by itself, or the card has no room left for it."""
    if size > FILE_MAX:
        return SourceError("That audio is too large to import", 413)
    limit = cards_create.MAX_DRAFT_BYTES // 1024 ** 3
    return SourceError(f"No room left: one card holds at most {limit} GB of audio. Put this one on another card.", 413)


class _Cancelled(Exception):
    """The admin cancelled the job."""


class SourceError(Exception):
    """A problem worded for the admin, with the HTTP status the route answers with."""

    def __init__(self, message: str, status: int = 502) -> None:
        super().__init__(message)
        self.status = status


# ---------------------------------------------------------------------------
# Safe fetching
# ---------------------------------------------------------------------------


def host_allowed(host: str) -> bool:
    host = (host or "").lower().rstrip(".")
    return any(host == d or host.endswith("." + d) for d in ALLOWED_DOMAINS)


def check_url(url: str) -> urllib.parse.SplitResult:
    """The parsed URL when it is an https URL to an allowed host; raises SourceError otherwise."""
    try:
        parts = urllib.parse.urlsplit(url)
        port = parts.port
    except ValueError:
        raise SourceError("That address is not allowed", 400) from None
    if parts.scheme != "https" or parts.username or parts.password or port not in (None, 443) or not host_allowed(parts.hostname or ""):
        raise SourceError("That address is not allowed", 400)
    return parts


def _public_address(addr: str) -> bool:
    try:
        return ipaddress.ip_address(addr.split("%")[0]).is_global
    except ValueError:
        return False


async def resolves_public(host: str) -> bool:
    """True when every address of the host is a public one."""
    try:
        infos = await asyncio.get_running_loop().getaddrinfo(host, 443, type=socket.SOCK_STREAM)
    except OSError:
        return False
    return bool(infos) and all(_public_address(i[4][0]) for i in infos)


def _client() -> httpx.AsyncClient:
    return httpx.AsyncClient(
        timeout=httpx.Timeout(15.0, read=30.0),
        headers={"User-Agent": USER_AGENT, "Accept": "*/*"},
        follow_redirects=False,
        transport=_transport,
    )


@asynccontextmanager
async def fetch(
    client: httpx.AsyncClient, url: str, check: Callable[[str], urllib.parse.SplitResult] = check_url
) -> AsyncIterator[httpx.Response]:
    """A streaming GET that follows redirects by hand, checking the address of every hop. Raises SourceError.

    `check` says which URLs may be asked for (by default the free audio sources'); the public-address rule always applies."""
    current = url
    for _hop in range(MAX_REDIRECTS + 1):
        parts = check(current)
        current = parts.geturl()  # a check may rewrite it (podcasts turn http into https)
        if not await resolves_public(parts.hostname or ""):
            raise SourceError("That address is not allowed", 400)
        try:
            request = client.build_request("GET", current)
            response = await client.send(request, stream=True)
        except httpx.TimeoutException:
            raise SourceError("The source took too long to answer") from None
        except (httpx.HTTPError, httpx.InvalidURL):
            raise SourceError("The source could not be reached") from None
        if response.status_code in (301, 302, 303, 307, 308):
            location = response.headers.get("location")
            await response.aclose()
            if not location:
                raise SourceError("The source sent a broken redirect")
            current = urllib.parse.urljoin(current, location)
            continue
        try:
            yield response
        finally:
            await response.aclose()
        return
    raise SourceError("The source redirected too many times")


async def _read_capped(response: httpx.Response, limit: int) -> bytes:
    chunks: list[bytes] = []
    size = 0
    async for chunk in response.aiter_bytes(64 * 1024):
        size += len(chunk)
        if size > limit:
            raise SourceError("The source sent too much data")
        chunks.append(chunk)
    return b"".join(chunks)


async def get_json(
    url: str, params: list[tuple[str, str]] | None = None, missing_ok: bool = False,
    check: Callable[[str], urllib.parse.SplitResult] | None = None,
) -> Any:
    """The JSON at the URL (with the query parameters added). A 404 gives None when `missing_ok`."""
    if params:
        url = f"{url}?{urllib.parse.urlencode(params)}"
    async with _client() as client:
        async with fetch(client, url, check or check_url) as response:
            if response.status_code == 404 and missing_ok:
                await response.aread()
                return None
            if response.status_code != 200:
                raise SourceError(f"The source answered with an error ({response.status_code})")
            raw = await _read_capped(response, JSON_MAX)
    try:
        return json.loads(raw)
    except ValueError:
        raise SourceError("The source sent an answer that could not be read") from None


async def get_picture(url: str, check: Callable[[str], urllib.parse.SplitResult] | None = None) -> bytes | None:
    """A cover picture (10 MB at most), or None when it cannot be had. Never raises."""
    try:
        async with _client() as client:
            async with fetch(client, url, check or check_url) as response:
                kind = response.headers.get("content-type", "").split(";")[0].strip().lower()
                if response.status_code != 200 or kind not in IMAGE_TYPES:
                    return None
                return await _read_capped(response, COVER_MAX)
    except (SourceError, httpx.HTTPError):
        return None


# ---------------------------------------------------------------------------
# Search
# ---------------------------------------------------------------------------


def _text(value: Any, limit: int = 2000) -> str:
    """Plain one-line-per-paragraph text: lists joined, HTML tags and entities removed."""
    if isinstance(value, list):
        value = " ".join(str(v) for v in value)
    value = re.sub(r"<br\s*/?>|</p>", "\n", str(value or ""), flags=re.I)
    value = html.unescape(re.sub(r"<[^>]+>", "", value))
    value = "\n".join(" ".join(line.split()) for line in value.splitlines())
    return re.sub(r"\n{3,}", "\n\n", value).strip()[:limit]


def _int(value: Any) -> int | None:
    try:
        number = int(float(value))
    except (TypeError, ValueError):
        return None
    return number if number >= 0 else None


def _https_picture(url: Any) -> str | None:
    try:
        check_url(str(url or ""))
    except SourceError:
        return None
    return str(url)


def _authors(book: dict[str, Any]) -> str:
    names = [" ".join(p for p in (a.get("first_name"), a.get("last_name")) if p) for a in book.get("authors") or []]
    return ", ".join(n for n in names if n)[:200]


def _librivox_result(book: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": str(book.get("id")),
        "source": "librivox",
        "title": _text(book.get("title"), 200),
        "author": _authors(book),
        "description": _text(book.get("description")),
        "language": _text(book.get("language"), 50),
        "duration": _int(book.get("totaltimesecs")),
        "coverUrl": _https_picture(book.get("coverart_thumbnail") or book.get("coverart_jpg")),
        "trackCount": _int(book.get("num_sections")),
    }


def _archive_result(doc: dict[str, Any]) -> dict[str, Any]:
    ident = str(doc.get("identifier") or "")
    return {
        "id": ident,
        "source": "archive",
        "title": _text(doc.get("title"), 200),
        "author": _text(doc.get("creator"), 200),
        "description": _text(doc.get("description")),
        "language": _text(doc.get("language"), 50),
        "duration": None,  # the search does not know it
        "coverUrl": ARCHIVE_COVER + urllib.parse.quote(ident) if ARCHIVE_ID.fullmatch(ident) else None,
        "trackCount": None,  # files_count counts every derivative file, so it is not a track count
    }


def _lucene(text: str) -> str:
    """Words only: the query language's special characters are dropped."""
    return " ".join(re.sub(r"[^\w\s'-]", " ", text, flags=re.U).split())[:100]


def _cached(key: str) -> Any:
    hit = _cache.get(key)
    if hit and time.time() - hit[0] < CACHE_TTL:
        return hit[1]
    _cache.pop(key, None)
    return None


def _remember(key: str, value: Any) -> None:
    if len(_cache) >= CACHE_MAX:
        for old in sorted(_cache, key=lambda k: _cache[k][0])[: CACHE_MAX // 4]:
            _cache.pop(old, None)
    _cache[key] = (time.time(), value)


async def search(source: str, query: str, page: int) -> dict[str, Any]:
    """{results, page, hasMore} for one page of a search. Raises SourceError when the remote fails."""
    if source not in SOURCES:
        raise SourceError("Unknown source (use librivox or archive)", 400)
    words = _lucene(query)
    if not words:
        raise SourceError("Type something to search for", 400)
    page = max(1, page)
    key = f"{source}|{words.casefold()}|{page}"
    cached = _cached(key)
    if cached is not None:
        return cached
    if source == "librivox":
        data = await get_json(
            LIBRIVOX_API,
            [("format", "json"), ("title", "^" + words), ("limit", str(PAGE_SIZE)), ("offset", str((page - 1) * PAGE_SIZE)), ("coverart", "1")],
            missing_ok=True,
        )
        books = data.get("books") if isinstance(data, dict) else None  # {"error": ...} when nothing matches
        books = books if isinstance(books, list) else []
        out = {"results": [_librivox_result(b) for b in books if isinstance(b, dict) and b.get("id")], "page": page, "hasMore": len(books) >= PAGE_SIZE}
    else:
        free = "(collection:librivoxaudio OR licenseurl:*publicdomain* OR licenseurl:*creativecommons*)"
        q = f'(title:("{words}") OR creator:("{words}")) AND mediatype:audio AND {free}'
        params = [("q", q), ("rows", str(PAGE_SIZE)), ("page", str(page)), ("output", "json"), ("sort[]", "downloads desc")]
        params += [("fl[]", f) for f in ("identifier", "title", "creator", "description", "language")]
        data = await get_json(ARCHIVE_SEARCH, params)
        response = data.get("response") if isinstance(data, dict) else None
        if not isinstance(response, dict):
            raise SourceError("The source sent an answer that could not be read")
        docs = [d for d in response.get("docs") or [] if isinstance(d, dict) and ARCHIVE_ID.fullmatch(str(d.get("identifier") or ""))]
        found = _int(response.get("numFound")) or 0
        out = {"results": [_archive_result(d) for d in docs], "page": page, "hasMore": page * PAGE_SIZE < found}
    _remember(key, out)
    return out


# ---------------------------------------------------------------------------
# What to download
# ---------------------------------------------------------------------------

_MP3_ORDER = ("VBR MP3", "128Kbps MP3", "MP3", "64Kbps MP3")
_AUDIO_SUFFIXES = (".mp3", ".m4a", ".ogg", ".flac")


def _natural(text: str) -> list[Any]:
    return [int(p) if p.isdigit() else p.casefold() for p in re.split(r"(\d+)", text)]


def ext_of(url: str) -> str:
    ext = Path(urllib.parse.urlsplit(url).path).suffix.lower()
    return ext if ext in cards_create.AUDIO_EXTENSIONS else ".mp3"


def _unnumber(title: str) -> str:
    """A file title without its leading track number ("01 - The Fox" -> "The Fox")."""
    return re.sub(r"^\s*\d{1,3}\s*[-._)]\s*", "", title).strip()


async def plan_librivox(book_id: str) -> dict[str, Any]:
    """{title, author, description, language, coverUrl, files: [{url, title}]} for a LibriVox book."""
    if not LIBRIVOX_ID.fullmatch(book_id or ""):
        raise SourceError("That is not a LibriVox book id", 400)
    data = await get_json(LIBRIVOX_API, [("format", "json"), ("id", book_id), ("extended", "1"), ("coverart", "1")], missing_ok=True)
    books = data.get("books") if isinstance(data, dict) else None
    if not books or not isinstance(books[0], dict):
        raise SourceError("That book was not found", 404)
    book = books[0]
    sections = sorted((s for s in book.get("sections") or [] if isinstance(s, dict)), key=lambda s: _int(s.get("section_number")) or 0)
    files = []
    for s in sections:
        url = str(s.get("listen_url") or "")
        try:
            check_url(url)
        except SourceError:
            continue
        files.append({"url": url, "title": _text(s.get("title"), 200) or f"Part {len(files) + 1}", "size": 0, "ext": ext_of(url)})
    if not files:
        raise SourceError("That book has no audio to download", 404)
    meta = _librivox_result(book)
    return {
        "title": meta["title"], "author": meta["author"], "description": meta["description"], "language": meta["language"],
        "coverUrl": _https_picture(book.get("coverart_jpg")), "files": files,
    }


async def plan_archive(identifier: str) -> dict[str, Any]:
    """The same as plan_librivox for an Internet Archive item. Refused unless it is public domain / openly licensed."""
    if not ARCHIVE_ID.fullmatch(identifier or ""):
        raise SourceError("That is not an Internet Archive item id", 400)
    data = await get_json(ARCHIVE_META + urllib.parse.quote(identifier), missing_ok=True)
    meta = data.get("metadata") if isinstance(data, dict) else None
    if not isinstance(meta, dict):
        raise SourceError("That item was not found", 404)
    collections = meta.get("collection") or []
    collections = [collections] if isinstance(collections, str) else collections
    license_url = str(meta.get("licenseurl") or "")
    if "librivoxaudio" not in collections and not FREE_LICENSE.search(license_url):
        raise SourceError("That item is not public domain or openly licensed, so it cannot be imported", 403)
    listed = [f for f in data.get("files") or [] if isinstance(f, dict) and str(f.get("name") or "").lower().endswith(_AUDIO_SUFFIXES)]
    chosen: list[dict[str, Any]] = []
    for fmt in (*_MP3_ORDER, "Ogg Vorbis", "Flac"):
        chosen = [f for f in listed if f.get("format") == fmt]
        if chosen:
            break
    if not chosen:
        raise SourceError("That item has no audio files to download", 404)
    chosen.sort(key=lambda f: (_int(str(f.get("track") or "").split("/")[0]) or 0, _natural(str(f["name"]))))
    files = []
    for f in chosen:
        name = str(f["name"])
        url = ARCHIVE_DOWNLOAD + urllib.parse.quote(identifier) + "/" + urllib.parse.quote(name)
        files.append({"url": url, "title": _unnumber(_text(f.get("title"), 200)) or Path(name).stem, "size": _int(f.get("size")) or 0, "ext": Path(name).suffix.lower()})
    return {
        "title": _text(meta.get("title"), 200), "author": _text(meta.get("creator"), 200),
        "description": _text(meta.get("description")), "language": _text(meta.get("language"), 50),
        "coverUrl": ARCHIVE_COVER + urllib.parse.quote(identifier), "files": files,
    }


# ---------------------------------------------------------------------------
# The import job (abs_import_jobs, kind "source")
# ---------------------------------------------------------------------------


def create_job(db, source: str, item_id: str, created_by: str | None, work: dict[str, Any] | None = None) -> str:
    """`work` is what the job needs but may not show (a feed address, what to try again)."""
    job_id = uuid.uuid4().hex[:12]
    now = time.time()
    db.execute(
        """INSERT INTO abs_import_jobs (id, kind, source_id, status, total, items_json, households_json, created_by, created_at, updated_at, work_json)
           VALUES (?, 'source', ?, 'running', 1, ?, '[]', ?, ?, ?, ?)""",
        (job_id, source, json.dumps([{"itemId": item_id, "source": source}]), created_by, now, now, json.dumps(work) if work else None),
    )
    return job_id


def create_retry(db, job_id: str, created_by: str | None) -> str:
    """A job that downloads only what failed in `job_id`. Raises SourceError (404 or 409)."""
    row = abs_import.get_job(db, job_id)
    if not row or row["kind"] != "source":
        raise SourceError("Import not found", 404)
    if abs_import.running_job(db, "source"):
        raise SourceError("A source import is already running. Wait for it to finish or cancel it.", 409)
    state = json.loads(row["work_json"] or "null")
    if not state or not state.get("failed"):
        raise SourceError("Nothing failed in that import", 409)
    draft_id = state.get("draftId")
    if draft_id:
        try:
            cards_create.load_draft(draft_id)
        except cards_create.DraftError:
            raise SourceError("That unfinished card is gone", 409) from None
        if cards_create.being_made(draft_id):
            raise SourceError("That card is being made", 409)
    item = json.loads(row["items_json"])[0]
    return create_job(db, item["source"], item["itemId"], created_by, {**state, "retryOf": job_id})


def start_job(job_id: str) -> None:
    async def runner() -> None:
        try:
            await _run(job_id)
        except Exception as exc:  # the message may hold an address, so only its kind is told
            abs_import._end(job_id, "interrupted", type(exc).__name__)
        finally:
            abs_import._cancelled.discard(job_id)
            abs_import._tasks.pop(job_id, None)

    task = asyncio.get_running_loop().create_task(runner())
    abs_import._tasks[job_id] = task
    task.add_done_callback(lambda _t: abs_import._tasks.pop(job_id, None))


def _progress(job_id: str, done: int, total: int) -> None:
    with get_db() as db:
        db.execute("UPDATE abs_import_jobs SET done = ?, total = ?, updated_at = ? WHERE id = ?", (done, total, time.time(), job_id))


async def _download(
    client: httpx.AsyncClient, url: str, target: Path, budget: int, cancelled: Callable[[], bool],
    check: Callable[[str], urllib.parse.SplitResult] | None = None, types: tuple[str, ...] = AUDIO_TYPES,
) -> int:
    """Streams one audio file to `target`; returns its size. Raises SourceError."""
    size = 0
    try:
        async with fetch(client, url, check or check_url) as response:
            kind = response.headers.get("content-type", "").split(";")[0].strip().lower()
            if response.status_code != 200:
                raise SourceError(f"A file could not be downloaded ({response.status_code})")
            if not kind.startswith(types):
                raise SourceError("The source sent something that is not audio")
            declared = _int(response.headers.get("content-length"))
            if declared is not None and (declared > FILE_MAX or declared > budget):
                raise too_large(declared)
            with target.open("wb") as out:
                async for chunk in response.aiter_bytes(256 * 1024):
                    size += len(chunk)
                    if size > FILE_MAX or size > budget:
                        raise too_large(size)
                    if cancelled():
                        raise _Cancelled
                    out.write(chunk)
    except httpx.TimeoutException:
        raise SourceError("The source took too long to answer") from None
    except httpx.HTTPError:
        raise SourceError("The source could not be reached") from None
    return size


async def _plan(source: str, item_id: str, work: dict[str, Any]) -> dict[str, Any]:
    """What to download: {title, author, description, language, coverUrl, order: [key], files: [{key, title, url, size, ext} or
    {key, title, error}]}. A retry asks only for what failed."""
    from . import podcasts, youtube

    retry = bool(work.get("retryOf"))
    if source == "youtube":
        if retry:
            files = [{k: v for k, v in f.items() if k not in ("error", "message")} for f in work["failed"]]
            return {**work["plan"], "order": work["order"], "files": [{**f, "size": 0, "ext": ".m4a"} for f in files]}
        return await youtube.plan(work["url"], work["wanted"])
    if source == "podcast":
        if retry:
            titles = {f["key"]: f["title"] for f in work["failed"]}
            feed = await podcasts.read_feed(work["feedUrl"], fresh=True)
            return {**work["plan"], "order": work["order"], "files": podcasts.files_for(feed, list(titles), titles),
                    "seen": feed["episodes"][0]["date"]}
        feed = await podcasts.read_feed(work["feedUrl"])
        files = podcasts.files_for(feed, work["wanted"])
        head = {k: feed[k] for k in ("title", "author", "description", "language", "coverUrl")}
        return {**head, "order": [f["key"] for f in files], "files": files, "seen": feed["episodes"][0]["date"]}
    if retry:
        return {**work["plan"], "order": work["order"], "files": work["failed"]}
    plan = await (plan_librivox(item_id) if source == "librivox" else plan_archive(item_id))
    files = [{**f, "key": str(i)} for i, f in enumerate(plan["files"])]
    return {**plan, "files": files, "order": [f["key"] for f in files]}


def _place(draft_id: str, name: str, path: Path, title: str | None, many: bool) -> str:
    """Adds one downloaded file to the draft; returns its track id."""
    meta = cards_create.load_draft(draft_id)
    return cards_create.ingest(meta, [(name, path)], title=title, many=many)[0]["id"]


async def _import(job_id: str, source: str, item_id: str, work: dict[str, Any], created_by: str | None,
                  result: dict[str, Any], cancelled: Callable[[], bool]) -> dict[str, Any]:
    """Downloads into a draft and fills `result`. Returns what to remember for a retry."""
    from . import podcasts, youtube

    podcast = source == "podcast"
    own_titles = source in ("podcast", "youtube")  # their track titles are better than the files' names
    check = podcasts.check_url if podcast else check_url
    types = podcasts.AUDIO_TYPES if podcast else AUDIO_TYPES
    from_helper = youtube.downloader(job_id) if source == "youtube" else None
    plan = await _plan(source, item_id, work)
    result["title"] = plan["title"]
    files = plan["files"]
    if len(files) > cards_create.MAX_DRAFT_FILES:
        raise SourceError(f"That has too many files (at most {cards_create.MAX_DRAFT_FILES})", 413)
    if sum(f.get("size", 0) for f in files) > cards_create.MAX_DRAFT_BYTES:
        raise SourceError("That audio is too large to import", 413)
    total = len(files) + 1  # the last step is checking the files
    _progress(job_id, 0, total)

    draft_id = work.get("draftId")
    created = draft_id is None
    if created:
        draft_id = (await asyncio.to_thread(cards_create.new_draft))["id"]
    keep = False
    added: list[str] = []
    leftovers: list[Path] = []
    try:
        before = [t["id"] for t in cards_create.load_draft(draft_id)["tracks"]]
        folder = cards_create.draft_dir(draft_id)
        failed: list[dict[str, Any]] = [{**f, "message": f["error"]} for f in files if f.get("error")]
        received: list[tuple[dict[str, Any], str, Path]] = []
        budget = cards_create.MAX_DRAFT_BYTES - cards_create.draft_bytes(draft_id)
        cover = None
        async with _client() as client:
            done = 0
            for f in files:
                if cancelled():
                    raise _Cancelled
                if not f.get("error"):
                    n = plan["order"].index(f["key"]) + 1
                    target = folder / f"incoming-{uuid.uuid4().hex}.part"
                    leftovers.append(target)
                    try:
                        if from_helper:
                            budget -= await from_helper(f, target, budget, cancelled)
                        else:
                            budget -= await _download(client, f["url"], target, budget, cancelled, check, types)
                        received.append((f, f"{n:03d} - {sanitize_name(f['title'], 'Part')}{f['ext']}", target))
                    except SourceError as exc:
                        target.unlink(missing_ok=True)
                        failed.append({**f, "message": str(exc)})
                done += 1
                _progress(job_id, done, total)
            if created and plan.get("coverUrl") and received:
                cover = await (youtube.cover(plan["coverUrl"]) if from_helper else get_picture(plan["coverUrl"], check))

        tracks: dict[str, str] = dict(work.get("tracks") or {})
        for f, name, path in received:
            if cancelled():
                raise _Cancelled
            try:
                track_id = await asyncio.to_thread(
                    _place, draft_id, name, path, f["title"] if own_titles else None, len(plan["order"]) > 1
                )
            except cards_create.DraftError as exc:
                if exc.status == 503 or exc.status == 404:
                    raise SourceError(str(exc), exc.status) from None
                failed.append({**f, "message": str(exc)})
                continue
            added.append(track_id)
            tracks[f["key"]] = track_id

        failed.sort(key=lambda f: plan["order"].index(f["key"]) if f["key"] in plan["order"] else len(plan["order"]))
        head = {k: plan.get(k) for k in ("title", "author", "description", "language", "coverUrl")}
        state = {"plan": head, "order": plan["order"], "failed": failed, "tracks": tracks, "feedUrl": work.get("feedUrl")}
        prefill = work.get("prefill")
        result["failed"] = [{"title": f["title"], "message": f["message"]} for f in failed]
        if not added and created:
            result.update(message=failed[0]["message"], canRetry=True)
            return {**state, "draftId": None, "snapshot": []}

        if added:
            keys = {track: key for key, track in tracks.items()}
            # In their right places, unless the draft's tracks were changed since the last import.
            if before and before == work.get("snapshot"):
                await asyncio.to_thread(
                    cards_create.order_tracks, draft_id, lambda t: plan["order"].index(keys[t]) if t in keys else len(plan["order"])
                )
            if podcast:
                await asyncio.to_thread(
                    cards_create.set_podcast, draft_id, work["feedUrl"], {tracks[f["key"]]: f["key"] for f, _n, _p in received if f["key"] in tracks},
                    plan["seen"],
                )
        if created:
            await asyncio.to_thread(
                cards_create.set_prefill, draft_id, head["title"], head["author"], head["description"], head["language"]
            )
            cover_url = None
            if cover:
                try:
                    await asyncio.to_thread(cards_create.set_uploaded_cover, draft_id, cover, source)
                    cover_url = f"/api/admin/cards/drafts/{draft_id}/cover"
                except (UploadError, cards_create.DraftError):
                    cover_url = None
            prefill = {**{k: head[k] for k in ("title", "author", "description", "language")}, "coverUrl": cover_url}
        result.update(status="created", draftId=draft_id, prefill=prefill)
        keep = True
        log_activity("source_import", user_id=created_by, client_name="Web",
                     details={"job": job_id, "source": source, "item": item_id, "draft": draft_id, "tracks": len(added), "failed": len(failed)})
        return {**state, "draftId": draft_id, "prefill": prefill,
                "snapshot": [t["id"] for t in cards_create.load_draft(draft_id)["tracks"]]}
    except _Cancelled:
        if not created and added:
            await asyncio.to_thread(cards_create.remove_tracks, draft_id, added)
        raise
    finally:
        for path in leftovers:
            path.unlink(missing_ok=True)
        if created and not keep:
            await asyncio.to_thread(cards_create.delete_draft, draft_id)


async def _run(job_id: str) -> None:
    from . import card_refresh

    def cancelled() -> bool:
        return job_id in abs_import._cancelled

    with get_db() as db:
        row = abs_import.get_job(db, job_id)
        item = json.loads(row["items_json"])[0]
        work = json.loads(row["work_json"] or "{}")
        created_by = row["created_by"]
    source, item_id = item["source"], item["itemId"]
    result: dict[str, Any] = {"itemId": item_id, "title": "", "status": "error"}
    state: dict[str, Any] | None = None
    try:
        if source == "podcast-refresh":
            result = await card_refresh.refresh(job_id, item_id, created_by, cancelled, bool(work.get("auto")))
        else:
            state = await _import(job_id, source, item_id, work, created_by, result, cancelled)
    except _Cancelled:
        result = {}  # the cancel route already ended the job
    except audio_prep.Cancelled:
        result = {}
    except (SourceError, audio_prep.AudioPrepError) as exc:
        result["message"] = str(exc)
    except Exception as exc:
        print(f"[warn] Source import {source}:{item_id} failed: {type(exc).__name__}")
        result["message"] = "Couldn't refresh this card" if source == "podcast-refresh" else "Couldn't import this"
    if not result:
        return
    with get_db() as db:
        row = abs_import.get_job(db, job_id)
        db.execute(
            "UPDATE abs_import_jobs SET results_json = ?, work_json = ?, done = ?, total = ?, updated_at = ? WHERE id = ?",
            (json.dumps([result]), json.dumps(state) if state else None, row["total"], row["total"], time.time(), job_id),
        )
        # What this retry took over is not offered again from the older job.
        if state and work.get("retryOf"):
            db.execute("UPDATE abs_import_jobs SET work_json = NULL WHERE id = ?", (work["retryOf"],))
    abs_import._end(job_id, "done")
