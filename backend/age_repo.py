"""The public GitHub repository `yack-order/library` as a place to look up a card's age by its ID.

It keeps a folder per card ID with copies of the shop's product pages. Fetching and reading them is here; the tables,
what to ask for and when are in store_ages.py.

Two layouts, the newer one tried first. Folder listings and trees come from the GitHub API (60 requests an hour
without a login); the files themselves come from raw.githubusercontent.com, which has no such limit.
"""
from __future__ import annotations

import asyncio
import json
import random
import re
import time
from typing import Any, Awaitable, Callable
from urllib.parse import quote

import httpx

from .store_ages import (
    _CARD_ID,
    BACKOFF_SECONDS,
    MIN_WAIT_SECONDS,
    PAGE_DEADLINE_SECONDS,
    RETRY_AFTER_CAP_SECONDS,
    STORES,
    TIMEOUT_SECONDS,
    USER_AGENT,
    FetchFailed,
    _retry_after,
    _stop,
    product_rows,
)

REPO = "yack-order/library"
_TREES = f"https://api.github.com/repos/{REPO}/git/trees/"
_RAW = f"https://raw.githubusercontent.com/{REPO}/main/"
# Newer layout first: (folder that holds the card folders, how a card folder is named).
LAYOUTS = (
    ("exports/scrubbed/v1/cards", re.compile(rf"({_CARD_ID.pattern})")),
    ("cards", re.compile(rf"\[({_CARD_ID.pattern})\]")),
)
LISTING_URLS = tuple(f"{_TREES}main:{folder}" for folder, _ in LAYOUTS)

_NEWER_FILE = re.compile(r"store/[0-9a-f]{64}\.json")
# Dated copies lack `_latest`, so they don't match.
_OLDER_FILE = re.compile(r"store/json/([a-z0-9-]+)\.yotoplay\.com,products,[^/\x00-\x1f]+_latest\.json")
_SHA = re.compile(r"[0-9a-f]{40}")
_LOCALES = {"en_US": "us", "en_GB": "uk", "en_CA": "ca", "en_AU": "au"}

MAX_LISTING_BYTES = 10 * 1024 * 1024
MAX_TREE_BYTES = 5 * 1024 * 1024
MAX_FILE_BYTES = 5 * 1024 * 1024
MAX_FILES = 4
# A listing with fewer card folders than this is not the repository we know.
MIN_FOLDERS = 1000
LISTING_SECONDS = 86400
PAUSE_SECONDS = 3.0
JITTER_SECONDS = 2.0
# The API is left alone once this few requests remain in the hour.
SPARE_REQUESTS = 5

# listing URL -> (when it was read, {card ID: folder sha}).
_listings: dict[str, tuple[float, dict[str, str]]] = {}
# host -> the time until which it must not be asked.
_blocked: dict[str, float] = {}


class RateLimited(Exception):
    def __init__(self, until: float, refused: bool):
        super().__init__("rate limited")
        self.until = until
        # True when a request was turned down, False when we held back ourselves.
        self.refused = refused


class Stopped(Exception):
    pass


def forget() -> None:
    """Drops what is kept in memory (for tests)."""
    _listings.clear()
    _blocked.clear()


def cached_listing(url: str, now: float) -> dict[str, str] | None:
    kept = _listings.get(url)
    return kept[1] if kept and now - kept[0] < LISTING_SECONDS else None


def _until(headers: httpx.Headers, now: float) -> float:
    """When to ask again: Retry-After or the reset time, at least a minute and at most a day from now."""
    wait = _retry_after(headers.get("retry-after", ""), now)
    if not wait:
        reset = headers.get("x-ratelimit-reset", "").strip()
        wait = int(reset) - now if reset.isdigit() and len(reset) < 12 else BACKOFF_SECONDS[0]
    return now + max(MIN_WAIT_SECONDS, min(float(RETRY_AFTER_CAP_SECONDS), wait))


def _json(body: bytes) -> Any:
    try:
        return json.loads(body)
    except (ValueError, RecursionError):
        raise FetchFailed("not readable") from None


def _tree(body: bytes) -> list[dict[str, Any]]:
    data = _json(body)
    if not isinstance(data, dict) or data.get("truncated") is not False or not isinstance(data.get("tree"), list):
        raise FetchFailed("listing incomplete or not readable")
    return [e for e in data["tree"] if isinstance(e, dict) and isinstance(e.get("path"), str)]


def parse_listing(body: bytes, name: re.Pattern[str]) -> dict[str, str]:
    """{card ID: folder sha}. Raises FetchFailed when it can't be trusted to be the whole list."""
    folders: dict[str, str] = {}
    for entry in _tree(body):
        found = name.fullmatch(entry["path"])
        sha = entry.get("sha")
        if found and entry.get("type") == "tree" and isinstance(sha, str) and _SHA.fullmatch(sha):
            folders[found.group(1)] = sha
    if len(folders) < MIN_FOLDERS:
        raise FetchFailed("too few folders in the listing")
    return folders


def card_files(body: bytes, newer: bool) -> list[tuple[str, str]]:
    """(path, store) of the product files to try, at most MAX_FILES. The newer layout's store is "" (the file says)."""
    paths = [e["path"] for e in _tree(body) if e.get("type") == "blob"]
    if newer:
        return [(p, "") for p in sorted(p for p in paths if _NEWER_FILE.fullmatch(p))][:MAX_FILES]
    found = [(m.group(0), m.group(1)) for p in paths if (m := _OLDER_FILE.fullmatch(p))]
    found = [(p, region if region in STORES else "other") for p, region in found]
    found.sort(key=lambda f: (STORES.index(f[1]) if f[1] in STORES else len(STORES), f[0]))
    return found[:MAX_FILES]


def parse_file(body: bytes, store: str) -> list[dict[str, Any]]:
    """The rows of one product page file, each with its store."""
    data = _json(body)
    if not store:
        try:
            props = data["props"]
            page = props["pageProps"]
            layout = page.get("layoutProps") or props.get("layoutProps")
            store = _LOCALES.get(layout["locale"], "other")
        except (KeyError, TypeError, AttributeError):
            store = "other"
    return [{**row, "store": store} for row in product_rows(data)]


def reason(exc: BaseException) -> str:
    return str(exc) if isinstance(exc, FetchFailed) else type(exc).__name__


class Repo:
    """One round's requests to the repository, paced and within the limits."""

    def __init__(
        self,
        client: httpx.AsyncClient,
        sleep: Callable[[float], Awaitable[Any]] = asyncio.sleep,
        clock: Callable[[], float] = time.time,
        jitter: Callable[[], float] = random.random,
    ) -> None:
        self.client, self.sleep, self.clock, self.jitter = client, sleep, clock, jitter
        self.asked = False

    def check(self, host: str = "api.github.com") -> None:
        if _stop.is_set():
            raise Stopped
        if _blocked.get(host, 0.0) > self.clock():
            raise RateLimited(_blocked[host], False)

    async def _read(self, url: str, limit: int) -> bytes:
        host = httpx.URL(url).host
        headers = {"User-Agent": USER_AGENT}
        if host == "api.github.com":
            headers["Accept"] = "application/vnd.github+json"
        async with self.client.stream("GET", url, headers=headers, follow_redirects=False, timeout=TIMEOUT_SECONDS) as res:
            now = self.clock()
            if res.status_code in (403, 429):
                _blocked[host] = _until(res.headers, now)
                raise RateLimited(_blocked[host], True)
            left = res.headers.get("x-ratelimit-remaining", "").strip()
            if left.isdigit() and int(left) <= SPARE_REQUESTS:
                _blocked[host] = _until(res.headers, now)
            if res.status_code != 200:
                raise FetchFailed(f"status {res.status_code}", res.status_code)
            body = bytearray()
            async for chunk in res.aiter_bytes(65536):
                body += chunk
                if len(body) > limit:
                    raise FetchFailed("too large")
            return bytes(body)

    async def get(self, url: str, limit: int) -> bytes:
        host = httpx.URL(url).host
        self.check(host)
        if self.asked:
            await self.sleep(PAUSE_SECONDS + self.jitter() * JITTER_SECONDS)
            self.check(host)
        self.asked = True
        return await asyncio.wait_for(self._read(url, limit), PAGE_DEADLINE_SECONDS)

    async def listing(self, url: str) -> dict[str, str]:
        body = await self.get(url, MAX_LISTING_BYTES)
        folders = await asyncio.to_thread(parse_listing, body, LAYOUTS[LISTING_URLS.index(url)][1])
        _listings[url] = (self.clock(), folders)
        return folders

    async def card(self, card_id: str, shas: list[str | None]) -> tuple[list[dict[str, Any]], list[str]]:
        """(rows, problems) from the card's folders (one sha or None per layout). The rows also cover whatever other
        cards the files list. The older layout is read only when the newer gave no age for this card."""
        rows: list[dict[str, Any]] = []
        problems: list[str] = []
        for i, sha in enumerate(shas):
            if not sha:
                continue
            folder = LAYOUTS[i][0] + "/" + (card_id if i == 0 else f"[{card_id}]")
            try:
                files = await asyncio.to_thread(card_files, await self.get(f"{_TREES}{sha}?recursive=1", MAX_TREE_BYTES), i == 0)
            except (RateLimited, Stopped):
                raise
            except Exception as exc:
                problems.append(reason(exc))
                continue
            for path, store in files:
                url = _RAW + "/".join(quote(part, safe="") for part in f"{folder}/{path}".split("/"))
                try:
                    found = await asyncio.to_thread(parse_file, await self.get(url, MAX_FILE_BYTES), store)
                except (RateLimited, Stopped):
                    raise
                except Exception as exc:
                    problems.append(reason(exc))
                    continue
                rows += found
                if any(r["card_id"] == card_id and "bundle" not in r["product_type"].lower() for r in found):
                    return rows, problems
            if any(r["card_id"] == card_id for r in rows):
                break
        return rows, problems
