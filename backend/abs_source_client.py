"""Small client for a remote Audiobookshelf server, called with an API key (Bearer).

This is the outgoing direction (Lantern reads from Audiobookshelf). The opposite one, Lantern posing as an
Audiobookshelf server for its apps, lives in routes_abs.py. The key is only ever put in a request header: it
is never logged, and never part of an error message.
"""
from __future__ import annotations

import base64
import re
from typing import Any, AsyncIterator
from urllib.parse import urlsplit

import httpx

TIMEOUT = httpx.Timeout(15.0, connect=8.0)

# Tests swap this for an httpx.MockTransport; None means the real network.
_transport: httpx.AsyncBaseTransport | None = None

SORTS = {
    "title": "media.metadata.title",
    "author": "media.metadata.authorName",
    "added": "addedAt",
    "duration": "media.duration",
}


class AbsError(Exception):
    """A failure to talk to Audiobookshelf, worded for the admin."""


def normalize_url(raw: str) -> str:
    """http(s) address without a trailing slash, or ValueError."""
    value = (raw or "").strip()
    parts = urlsplit(value)
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise ValueError("The address must start with http:// or https://")
    if parts.username or parts.password or parts.query or parts.fragment:
        raise ValueError("The address can't contain a login, query or fragment")
    return value.rstrip("/")


def _client(base_url: str, api_key: str | None) -> httpx.AsyncClient:
    headers = {"Accept": "application/json"}
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    return httpx.AsyncClient(
        base_url=base_url,
        headers=headers,
        timeout=TIMEOUT,
        follow_redirects=True,
        transport=_transport,
    )


def _check(res: httpx.Response) -> None:
    if res.status_code in (401, 403):
        raise AbsError("The API key was refused")
    if res.status_code == 404:
        raise AbsError("Audiobookshelf doesn't have that")
    if res.status_code >= 400:
        raise AbsError(f"The server answered with an error ({res.status_code})")


async def _get_json(base_url: str, api_key: str | None, path: str, params: dict[str, Any] | None = None) -> Any:
    try:
        async with _client(base_url, api_key) as client:
            res = await client.get(path, params=params)
    except httpx.HTTPError:
        raise AbsError("Couldn't reach the server") from None
    _check(res)
    try:
        return res.json()
    except ValueError:
        raise AbsError("That doesn't look like an Audiobookshelf server") from None


def _dict(value: Any) -> dict[str, Any]:
    return value if isinstance(value, dict) else {}


def _list(value: Any) -> list[Any]:
    return value if isinstance(value, list) else []


def _text(value: Any) -> str:
    return value.strip() if isinstance(value, str) else ""


def _num(value: Any) -> float:
    return float(value) if isinstance(value, (int, float)) and not isinstance(value, bool) else 0.0


async def check_connection(base_url: str, api_key: str) -> dict[str, Any]:
    """Checks the address and then the key. Returns who the key belongs to."""
    ping = await _get_json(base_url, None, "/ping")  # no key: /ping is public
    if not isinstance(ping, dict) or not ping.get("success"):
        raise AbsError("That doesn't look like an Audiobookshelf server")
    me = _dict(await _get_json(base_url, api_key, "/api/me"))
    return {"username": _text(me.get("username"))}


async def libraries(base_url: str, api_key: str) -> list[dict[str, Any]]:
    data = _dict(await _get_json(base_url, api_key, "/api/libraries"))
    out = []
    for lib in _list(data.get("libraries")):
        lib = _dict(lib)
        # Only audiobook libraries; podcasts aren't cards.
        if lib.get("id") and lib.get("mediaType", "book") == "book":
            out.append({"id": str(lib["id"]), "name": _text(lib.get("name")) or "Library"})
    return out


async def filter_data(base_url: str, api_key: str, library_id: str) -> dict[str, list[dict[str, str]]]:
    data = _dict(await _get_json(base_url, api_key, f"/api/libraries/{_path(library_id)}/filterdata"))

    def pairs(key: str) -> list[dict[str, str]]:
        rows = [{"id": str(_dict(x).get("id")), "name": _text(_dict(x).get("name"))} for x in _list(data.get(key)) if _dict(x).get("id")]
        return sorted((r for r in rows if r["name"]), key=lambda r: r["name"].lower())

    return {"authors": pairs("authors"), "series": pairs("series")}


def _path(segment: str) -> str:
    # Ids go into a URL path: nothing that could climb out of it.
    if not re.fullmatch(r"[A-Za-z0-9_\-]{1,100}", segment or ""):
        raise AbsError("Audiobookshelf doesn't have that")
    return segment


def _series_label(meta: dict[str, Any]) -> str:
    return _text(meta.get("seriesName"))


def summarize(item: Any) -> dict[str, Any]:
    """The few fields the browser needs from a (minified) library item."""
    item = _dict(item)
    media = _dict(item.get("media"))
    meta = _dict(media.get("metadata"))
    author = _text(meta.get("authorName"))
    if not author:
        author = ", ".join(_text(_dict(a).get("name")) for a in _list(meta.get("authors")) if _text(_dict(a).get("name")))
    series = _series_label(meta)
    if not series:
        first = _dict(next(iter(_list(meta.get("series"))), None))
        series = _text(first.get("name"))
        seq = _text(first.get("sequence"))
        series = f"{series} #{seq}" if series and seq else series
    authors = [_text(_dict(a).get("name")) for a in _list(meta.get("authors")) if _text(_dict(a).get("name"))]
    if not authors and author:
        authors = [a.strip() for a in author.split(",") if a.strip()]
    series_names = [_text(_dict(x).get("name")) for x in _list(meta.get("series")) if _text(_dict(x).get("name"))]
    if not series_names and series:
        # "Saga #1, Other #2": drop the numbers.
        series_names = [re.sub(r"\s*#\S*$", "", part).strip() for part in series.split(",") if part.strip()]
    return {
        "id": str(item.get("id") or ""),
        "title": _text(meta.get("title")) or "Untitled",
        "subtitle": _text(meta.get("subtitle")),
        "authors": authors,
        "seriesNames": series_names,
        "author": author,
        "narrator": _text(meta.get("narratorName")),
        "series": series,
        "duration": _num(media.get("duration")),
        "year": _text(meta.get("publishedYear")),
    }


async def list_items(
    base_url: str,
    api_key: str,
    library_id: str,
    *,
    page: int = 0,
    limit: int = 24,
    sort: str = "title",
    desc: bool = False,
    author_id: str = "",
    series_id: str = "",
) -> dict[str, Any]:
    """One page (ABS pages from 0). limit=0 asks for everything."""
    params: dict[str, Any] = {
        "limit": limit,
        "page": page,
        "sort": SORTS.get(sort, SORTS["title"]),
        "desc": 1 if desc else 0,
        "minified": 1,
    }
    if author_id:
        params["filter"] = "authors." + base64.b64encode(author_id.encode()).decode()
    elif series_id:
        params["filter"] = "series." + base64.b64encode(series_id.encode()).decode()
    data = _dict(await _get_json(base_url, api_key, f"/api/libraries/{_path(library_id)}/items", params))
    items = [summarize(i) for i in _list(data.get("results"))]
    return {"items": [i for i in items if i["id"]], "total": int(_num(data.get("total"))) or len(items)}


SEARCH_LIMIT = 100


async def search_items(base_url: str, api_key: str, library_id: str, query: str, limit: int = SEARCH_LIMIT) -> tuple[list[dict[str, Any]], bool]:
    """Matching books, and whether Audiobookshelf stopped at the limit (there may be more)."""
    data = _dict(await _get_json(base_url, api_key, f"/api/libraries/{_path(library_id)}/search", {"q": query, "limit": limit}))
    hits = _list(data.get("book"))
    out = []
    for hit in hits:
        item = summarize(_dict(hit).get("libraryItem"))
        if item["id"]:
            out.append(item)
    return out, len(hits) >= limit


_TAGS = re.compile(r"<[^>]+>")


def _plain(value: Any) -> str:
    text = _TAGS.sub(" ", value) if isinstance(value, str) else ""
    return re.sub(r"[ \t]+", " ", text.replace("<br>", "\n")).strip()


async def get_item(base_url: str, api_key: str, item_id: str) -> dict[str, Any]:
    item = _dict(await _get_json(base_url, api_key, f"/api/items/{_path(item_id)}", {"expanded": 1}))
    media = _dict(item.get("media"))
    meta = _dict(media.get("metadata"))
    chapters = []
    for i, ch in enumerate(_list(media.get("chapters"))):
        ch = _dict(ch)
        chapters.append(
            {"title": _text(ch.get("title")) or f"Chapter {i + 1}", "start": _num(ch.get("start")), "end": _num(ch.get("end"))}
        )
    # audioFiles carry the file id (ino) that the file endpoint needs; tracks are only a fallback.
    files = [f for f in _list(media.get("audioFiles")) if not _dict(f).get("exclude") and not _dict(f).get("invalid")]
    files = files or _list(media.get("tracks"))
    tracks = []
    for i, f in enumerate(files):
        f = _dict(f)
        meta_f = _dict(f.get("metadata"))
        tracks.append(
            {
                "index": int(_num(f.get("index"))) or i + 1,
                "title": _text(f.get("title")) or _text(meta_f.get("filename")) or f"Part {i + 1}",
                "duration": _num(f.get("duration")),
                "ino": _text(f.get("ino")),
                "mimeType": _text(f.get("mimeType")),
                "size": int(_num(meta_f.get("size"))),
            }
        )
    tracks.sort(key=lambda t: t["index"])
    return {
        "id": str(item.get("id") or item_id),
        "title": _text(meta.get("title")) or "Untitled",
        "subtitle": _text(meta.get("subtitle")),
        "authors": [_text(_dict(a).get("name")) for a in _list(meta.get("authors")) if _text(_dict(a).get("name"))],
        "narrators": [n.strip() for n in _list(meta.get("narrators")) if isinstance(n, str) and n.strip()],
        "series": [
            {"name": _text(_dict(s).get("name")), "sequence": _text(_dict(s).get("sequence"))}
            for s in _list(meta.get("series"))
            if _text(_dict(s).get("name"))
        ],
        "genres": [g.strip() for g in _list(meta.get("genres")) if isinstance(g, str) and g.strip()],
        "description": _plain(meta.get("description")),
        "year": _text(meta.get("publishedYear")),
        "language": _text(meta.get("language")),
        "duration": _num(media.get("duration")),
        "chapters": chapters,
        "tracks": tracks,
    }


COVER_TYPES = ("image/jpeg", "image/png", "image/webp", "image/gif")
COVER_MAX_BYTES = 5 * 1024 * 1024


async def open_cover(base_url: str, api_key: str, item_id: str) -> tuple[str, AsyncIterator[bytes]]:
    """Starts the cover download: its content type and a byte stream that closes the connection when it ends.

    Only plain raster images pass (an SVG would run script from our own address), and no more than COVER_MAX_BYTES.
    """
    client = _client(base_url, api_key)
    try:
        req = client.build_request("GET", f"/api/items/{_path(item_id)}/cover", headers={"Accept": "image/*"})
        res = await client.send(req, stream=True)
    except httpx.HTTPError:
        await client.aclose()
        raise AbsError("Couldn't reach the server") from None
    except AbsError:
        await client.aclose()
        raise

    async def close() -> None:
        await res.aclose()
        await client.aclose()

    try:
        _check(res)
        kind = res.headers.get("content-type", "").split(";")[0].strip().lower()
        if kind not in COVER_TYPES:
            raise AbsError("Audiobookshelf has no usable cover for that")
        declared = res.headers.get("content-length", "")
        if declared.isdigit() and int(declared) > COVER_MAX_BYTES:
            raise AbsError("That cover is too large")
    except AbsError:
        await close()
        raise

    async def body() -> AsyncIterator[bytes]:
        total = 0
        try:
            async for chunk in res.aiter_bytes():
                total += len(chunk)
                if total > COVER_MAX_BYTES:
                    raise AbsError("That cover is too large")
                yield chunk
        finally:
            await close()

    return kind, body()


# --- audio -----------------------------------------------------------------------------------------

AUDIO_TIMEOUT = httpx.Timeout(30.0, connect=8.0, read=60.0)
FORWARDED_HEADERS = ("content-type", "content-length", "content-range", "accept-ranges")


def open_file(base_url: str, api_key: str, item_id: str, ino: str, range_header: str | None) -> tuple[httpx.Client, httpx.Response]:
    """Starts a download of one audio file, passing a Range along. The caller must close both when done.

    Blocking on purpose: it runs in a worker thread behind a streaming response. The key stays in the
    request header and never reaches the caller's client.
    """
    headers = {"Authorization": f"Bearer {api_key}", "Accept-Encoding": "identity"}
    if range_header:
        headers["Range"] = range_header
    client = httpx.Client(base_url=base_url, headers=headers, timeout=AUDIO_TIMEOUT, follow_redirects=True, transport=_transport)  # type: ignore[arg-type]
    try:
        req = client.build_request("GET", f"/api/items/{_path(item_id)}/file/{_path(ino)}")
        res = client.send(req, stream=True)
    except httpx.HTTPError:
        client.close()
        raise AbsError("Couldn't reach the server") from None
    except AbsError:
        client.close()
        raise
    return client, res
