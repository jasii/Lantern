"""Age ranges for cards with no age, looked up by card ID in a gentle background job.

Only library cards with no age are looked up, and when there are none nothing is fetched at all. A public GitHub
repository that keeps copies of product data per card ID is asked (age_repo.py). What it learned is kept: a failed
lookup changes nothing, and a product that leaves the catalog keeps its age.

A looked-up age only fills a gap: an admin's own age and an archive's own age win. It is laid over the cards in
`build_library` and is not part of a card's offline version (offline.py), so learning one never makes a phone
download the audio again.
"""
from __future__ import annotations

import asyncio
import random
import re
import sqlite3
import threading
import time
from email.utils import parsedate_to_datetime
from typing import Any, Awaitable, Callable

import httpx

from . import archives
from .config import STORE_AGES
from .db import get_db

# In the order an age is preferred when regions differ.
STORES = ("us", "uk", "ca", "au")

USER_AGENT = "Mozilla/5.0 (compatible; library-age-lookup/1.0)"
MAX_AGE = 18
TIMEOUT_SECONDS = 60.0
# For one whole response, so a server that trickles bytes can't hold the worker.
PAGE_DEADLINE_SECONDS = 300.0

START_DELAY_SECONDS = 60.0
BACKOFF_SECONDS = (3600, 6 * 3600, 24 * 3600)
RETRY_AFTER_CAP_SECONDS = 24 * 3600
MIN_WAIT_SECONDS = 60.0
MAX_WAIT_SECONDS = 3600.0
# How long "the repository has nothing for this card" stands before checking again.
REPO_RETRY_SECONDS = 14 * 86400
# A card that can't be read this many times waits REPO_RETRY_SECONDS before trying again.
MAX_CARD_FAILURES = 3
# Cards made in the app and from Audiobookshelf books have IDs of our own, eight long with these starts.
OWN_ID_PREFIXES = ("lnt", "abs")
# Ids per query, under SQLite's limit on parameters.
CHUNK = 900

_CARD_ID = re.compile(r"[A-Za-z0-9]{4,8}")


def init_store_ages(db: sqlite3.Connection) -> None:
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS store_age_products (
            store TEXT NOT NULL,
            handle TEXT NOT NULL,
            card_id TEXT NOT NULL,
            title TEXT NOT NULL DEFAULT '',
            product_type TEXT NOT NULL DEFAULT '',
            min_age INTEGER NOT NULL,
            max_age INTEGER,
            updated_at REAL NOT NULL,
            PRIMARY KEY (store, handle, card_id)
        );
        CREATE INDEX IF NOT EXISTS idx_store_age_card ON store_age_products(card_id);
        CREATE TABLE IF NOT EXISTS store_age_pages (
            url TEXT PRIMARY KEY,
            last_ok REAL,
            last_try REAL,
            failures INTEGER NOT NULL DEFAULT 0,
            next_try REAL NOT NULL DEFAULT 0,
            error TEXT NOT NULL DEFAULT ''
        );
        CREATE TABLE IF NOT EXISTS store_age_lookups (
            card_id TEXT PRIMARY KEY,
            repo_checked REAL,
            repo_next REAL,
            failures INTEGER NOT NULL DEFAULT 0,
            store_checked REAL
        );
        """
    )


# ---------------------------------------------------------------------------
# Reading a page
# ---------------------------------------------------------------------------


def _ages(value: Any) -> tuple[int, int | None] | None:
    """(min, max) of a product's ageRange, max None when open ended; None when it can't be used."""
    if not isinstance(value, list) or len(value) != 2:
        return None
    for v in value:
        if v is not None and (type(v) is not int or not 0 <= v <= MAX_AGE):
            return None
    low, high = value
    if low is None and high is None:
        return None
    low = 0 if low is None else low
    if high is not None and low > high:
        return None
    return low, high


def product_rows(data: Any) -> list[dict[str, Any]]:
    """One row per (product, card) with a usable age, from anywhere in a page's data."""
    rows: dict[tuple[str, str], dict[str, Any]] = {}
    # The products' place in the data is not fixed, so look everywhere (a stack, not recursion).
    stack = [data]
    while stack:
        node = stack.pop()
        if isinstance(node, list):
            stack.extend(reversed(node))
            continue
        if not isinstance(node, dict):
            continue
        stack.extend(reversed(list(node.values())))
        handle, tags = node.get("handle"), node.get("tags")
        ages = _ages(node.get("ageRange"))
        if not isinstance(handle, str) or not handle or not isinstance(tags, list) or ages is None:
            continue
        title, kind = node.get("title"), node.get("productType")
        for tag in tags:
            if not isinstance(tag, str) or not tag.startswith("content-id:"):
                continue
            card_id = tag[len("content-id:"):].strip()
            if not _CARD_ID.fullmatch(card_id):
                continue
            rows.setdefault(
                (handle, card_id),
                {
                    "handle": handle,
                    "card_id": card_id,
                    "title": title if isinstance(title, str) else "",
                    "product_type": kind if isinstance(kind, str) else "",
                    "min_age": ages[0],
                    "max_age": ages[1],
                },
            )
    return list(rows.values())


def save_page(db: sqlite3.Connection, store: str, rows: list[dict[str, Any]], now: float) -> None:
    """Adds or updates the page's rows in one transaction. Nothing is deleted."""
    with db:
        db.executemany(
            "INSERT INTO store_age_products (store, handle, card_id, title, product_type, min_age, max_age, updated_at) "
            "VALUES (:store, :handle, :card_id, :title, :product_type, :min_age, :max_age, :updated_at) "
            "ON CONFLICT(store, handle, card_id) DO UPDATE SET title = excluded.title, product_type = excluded.product_type, "
            "min_age = excluded.min_age, max_age = excluded.max_age, updated_at = excluded.updated_at",
            [{**row, "store": store, "updated_at": now} for row in rows],
        )


# ---------------------------------------------------------------------------
# Using the ages
# ---------------------------------------------------------------------------


def _preference(row: sqlite3.Row) -> tuple[Any, ...]:
    """Lowest wins: a product of its own before a bundle, then the store order, the narrowest range, the handle."""
    store = STORES.index(row["store"]) if row["store"] in STORES else len(STORES)
    span = float("inf") if row["max_age"] is None else row["max_age"] - row["min_age"]
    return ("bundle" in row["product_type"].lower(), store, span, row["handle"])


def _label(low: int, high: int | None) -> str:
    if high is None:
        return f"{low}+"
    return str(low) if low == high else f"{low}-{high}"


def ages_for(db: sqlite3.Connection, card_ids: list[str]) -> dict[str, str]:
    """card ID -> age range ("3-8", "8+" or "5") for those the store knows. IDs are case sensitive."""
    ids = list(dict.fromkeys(card_ids))
    best: dict[str, sqlite3.Row] = {}
    for i in range(0, len(ids), CHUNK):
        part = ids[i:i + CHUNK]
        marks = ",".join("?" * len(part))
        for row in db.execute(f"SELECT * FROM store_age_products WHERE card_id IN ({marks})", part):
            current = best.get(row["card_id"])
            if current is None or _preference(row) < _preference(current):
                best[row["card_id"]] = row
    return {card_id: _label(row["min_age"], row["max_age"]) for card_id, row in best.items()}


def apply_store_ages(cards: list[dict[str, Any]], db: sqlite3.Connection) -> list[dict[str, Any]]:
    """The cards with the store's age on those that have none (copies, marked `ageFromStore`; a blank age that was
    replaced is kept as `ageBeforeStore` for the offline version)."""
    wanted: dict[int, str] = {}
    for i, card in enumerate(cards):
        meta = card.get("card") or {}
        card_id = str(meta.get("CardID") or "").strip()
        if card_id and not str(meta.get("AgeRange") or "").strip():
            wanted[i] = card_id
    if not wanted:
        return cards
    try:
        found = ages_for(db, list(wanted.values()))
    except sqlite3.OperationalError:  # tables not made yet
        return cards
    out = list(cards)
    for i, card_id in wanted.items():
        if card_id not in found:
            continue
        meta = cards[i].get("card") or {}
        copy = {**cards[i], "card": {**meta, "AgeRange": found[card_id]}, "ageFromStore": True}
        if meta.get("AgeRange") is not None:
            copy["ageBeforeStore"] = meta["AgeRange"]
        out[i] = copy
    return out


# ---------------------------------------------------------------------------
# Fetching
# ---------------------------------------------------------------------------


class FetchFailed(Exception):
    def __init__(self, reason: str, status: int = 0, retry_after: float = 0.0):
        super().__init__(reason)
        self.status = status
        self.retry_after = retry_after


def _retry_after(value: str, now: float) -> float:
    """Seconds asked for by a Retry-After header (seconds or an HTTP date), capped; 0 when absent or unreadable."""
    value = value.strip()
    if not value:
        return 0.0
    try:
        seconds = float(value) if value.isdigit() else parsedate_to_datetime(value).timestamp() - now
    except (TypeError, ValueError, OverflowError):
        return 0.0
    return max(0.0, min(seconds, float(RETRY_AFTER_CAP_SECONDS)))


# ---------------------------------------------------------------------------
# The worker
# ---------------------------------------------------------------------------


def _page_rows(db: sqlite3.Connection) -> dict[str, sqlite3.Row]:
    return {r["url"]: r for r in db.execute("SELECT * FROM store_age_pages")}


def _reserve(url: str, now: float) -> None:
    """Written before the request, so a crash or restart in the middle does not ask again at once."""
    with get_db() as db:
        db.execute(
            "INSERT INTO store_age_pages (url, last_try, next_try) VALUES (?, ?, ?) "
            "ON CONFLICT(url) DO UPDATE SET last_try = excluded.last_try, next_try = excluded.next_try",
            (url, now, now + BACKOFF_SECONDS[0]),
        )


def _save_failed(url: str, now: float, reason: str, retry_after: float = 0.0) -> None:
    """Records a failed listing request with exponential backoff."""
    with get_db() as db:
        row = db.execute("SELECT failures FROM store_age_pages WHERE url = ?", (url,)).fetchone()
        failures = (row["failures"] if row else 0) + 1
        delay = max(BACKOFF_SECONDS[min(failures, len(BACKOFF_SECONDS)) - 1], retry_after)
        db.execute(
            "UPDATE store_age_pages SET failures = ?, next_try = ?, error = ? WHERE url = ?",
            (failures, now + delay, reason[:200], url),
        )


_stop = threading.Event()


def _wanted_cards() -> list[str]:
    """IDs of library cards with no age (after the admin's edits) that nothing is known about yet. Only the cards
    already indexed are looked at, so this never starts a scan. Call it in a thread."""
    from .card_overrides import apply_overrides

    with get_db() as db:
        ids = []
        for card in apply_overrides(archives.indexed_cards(), db):
            meta = card.get("card") or {}
            card_id = str(meta.get("CardID") or "").strip()
            own = len(card_id) == 8 and card_id.startswith(OWN_ID_PREFIXES)
            if _CARD_ID.fullmatch(card_id) and not own and card.get("source") != "audiobookshelf":
                if not str(meta.get("AgeRange") or "").strip():
                    ids.append(card_id)
        known = ages_for(db, ids)
    return [i for i in dict.fromkeys(ids) if i not in known]


def _lookups() -> dict[str, sqlite3.Row]:
    with get_db() as db:
        return {r["card_id"]: r for r in db.execute("SELECT * FROM store_age_lookups")}


def _set_lookup(card_id: str, **values: Any) -> None:
    columns = ", ".join(values)
    updates = ", ".join(f"{c} = excluded.{c}" for c in values)
    with get_db() as db:
        db.execute(
            f"INSERT INTO store_age_lookups (card_id, {columns}) VALUES (?{', ?' * len(values)}) "
            f"ON CONFLICT(card_id) DO UPDATE SET {updates}",
            (card_id, *values.values()),
        )


def _save_new(rows: list[dict[str, Any]], now: float) -> int:
    """Saves the rows of cards nothing is known about yet; returns how many cards that taught."""
    with get_db() as db:
        known = ages_for(db, [r["card_id"] for r in rows])
        new = [r for r in rows if r["card_id"] not in known]
        for store in dict.fromkeys(r["store"] for r in new):
            save_page(db, store, [r for r in new if r["store"] == store], now)
    return len({r["card_id"] for r in new})


def _listing_failed(url: str, now: float, reason: str, retry_after: float = 0.0) -> None:
    """As a failed listing. `last_ok` of a failing one is when the failing began."""
    with get_db() as db:
        db.execute("UPDATE store_age_pages SET last_ok = ? WHERE url = ? AND failures = 0", (now, url))
    _save_failed(url, now, reason, retry_after)


async def _listings(repo: Any) -> list[dict[str, str]] | None:
    """Both folder listings, newer first; None when they can't be had now."""
    from . import age_repo

    out = []
    for url in age_repo.LISTING_URLS:
        folders = age_repo.cached_listing(url, repo.clock())
        if folders is None:
            with get_db() as db:
                row = _page_rows(db).get(url)
            if row and row["next_try"] > repo.clock():
                return None
            repo.check()
            _reserve(url, repo.clock())
            try:
                folders = await repo.listing(url)
            except age_repo.RateLimited as exc:
                if exc.refused:
                    print("[warn] Store ages: repository listing refused: rate limited")
                    _listing_failed(url, repo.clock(), "rate limited", exc.until - repo.clock())
                raise
            except age_repo.Stopped:
                raise
            except Exception as exc:
                print(f"[warn] Store ages: repository listing failed: {age_repo.reason(exc)[:120]}")
                _listing_failed(url, repo.clock(), age_repo.reason(exc))
                return None
            with get_db() as db:
                db.execute("UPDATE store_age_pages SET last_ok = ?, failures = 0, error = '' WHERE url = ?", (repo.clock(), url))
        out.append(folders)
    return out


async def _ask_repo(repo: Any, wanted: list[str], counts: dict[str, int]) -> float:
    """Looks up the wanted cards that are due. Returns the time a rate limit cut it short until, else 0."""
    from . import age_repo

    rows = _lookups()
    due = [i for i in wanted if i not in rows or (rows[i]["repo_next"] or 0) <= repo.clock()]
    if not due:
        return 0.0
    try:
        listings = await _listings(repo)
        if listings is None:
            return 0.0
        for card_id in due:
            if _stop.is_set():
                break
            with get_db() as db:
                if ages_for(db, [card_id]):  # taught by an earlier card's files
                    continue
            now = repo.clock()
            row = rows.get(card_id)
            shas = [folders.get(card_id) for folders in listings]
            if not any(shas):
                _set_lookup(card_id, repo_checked=now, repo_next=now + REPO_RETRY_SECONDS, failures=0)
                counts["nothing"] += 1
                continue
            repo.check()
            _set_lookup(card_id, repo_next=now + BACKOFF_SECONDS[0])
            try:
                found, problems = await repo.card(card_id, shas)
            except (age_repo.RateLimited, age_repo.Stopped):
                _set_lookup(card_id, repo_next=row["repo_next"] if row else None)  # not reached: still due
                raise
            counts["asked"] += 1
            now = repo.clock()
            counts["learned"] += await asyncio.to_thread(_save_new, found, now)
            if any(r["card_id"] == card_id for r in found):
                _set_lookup(card_id, repo_next=now + REPO_RETRY_SECONDS, failures=0)
                continue
            failures = (row["failures"] if row else 0) + 1 if problems else 0
            if problems:
                print(f"[warn] Store ages: card {card_id} could not be read: {problems[0][:120]}")
                counts["failed"] += 1
            if problems and failures < MAX_CARD_FAILURES:
                delay = BACKOFF_SECONDS[min(failures, len(BACKOFF_SECONDS)) - 1]
                _set_lookup(card_id, repo_next=now + delay, failures=failures)
            else:
                _set_lookup(card_id, repo_checked=now, repo_next=now + REPO_RETRY_SECONDS, failures=0)
                counts["nothing"] += not problems
    except age_repo.RateLimited as exc:
        return exc.until
    except age_repo.Stopped:
        pass
    return 0.0


async def run_round(
    client: httpx.AsyncClient,
    sleep: Callable[[float], Awaitable[Any]] = asyncio.sleep,
    clock: Callable[[], float] = time.time,
    jitter: Callable[[], float] = random.random,
) -> float:
    """Looks up the cards with no age and returns the seconds until it should look again."""
    from .age_repo import Repo

    wanted = await asyncio.to_thread(_wanted_cards)
    if not wanted or _stop.is_set():
        return MAX_WAIT_SECONDS
    counts = dict.fromkeys(("asked", "learned", "nothing", "failed"), 0)
    repo = Repo(client, sleep, clock, jitter)
    limited = await _ask_repo(repo, wanted, counts)

    wait = max(MIN_WAIT_SECONDS, limited - clock()) if limited else MAX_WAIT_SECONDS
    if any(counts.values()):
        print(
            f"Store ages: {len(wanted)} cards without an age; {counts['asked']} read from the repository, "
            f"{counts['nothing']} not found there, {counts['learned']} ages learned there, "
            f"{counts['failed']} failures"
        )
    return wait


async def run(
    client: httpx.AsyncClient | None = None,
    sleep: Callable[[float], Awaitable[Any]] = asyncio.sleep,
    clock: Callable[[], float] = time.time,
    jitter: Callable[[], float] = random.random,
) -> None:
    """The worker. Never raises; cancelled and stopped at shutdown. Does nothing when STORE_AGES is 0."""
    if not STORE_AGES:
        return
    _stop.clear()
    await sleep(START_DELAY_SECONDS)
    own = client is None
    try:
        while not _stop.is_set():
            try:
                if client is None:
                    client = httpx.AsyncClient(timeout=TIMEOUT_SECONDS)
                wait = await run_round(client, sleep, clock, jitter)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                print(f"[warn] Store age worker problem: {type(exc).__name__}")
                wait = MAX_WAIT_SECONDS
            await sleep(wait)
    finally:
        if own and client is not None:
            await client.aclose()


def stop() -> None:
    """Tells the worker to ask for nothing more (the task itself is cancelled by the caller)."""
    _stop.set()
