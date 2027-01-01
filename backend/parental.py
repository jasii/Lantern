"""Parent controls for kid accounts: quiet hours, a daily listening limit, card approval and an age filter.

Every path a kid can list or stream from goes through the helpers here. Admins are never restricted.
Times use the server's local clock (the container TZ).
"""
from __future__ import annotations

import datetime as dt
import re
import sqlite3
import time
from typing import Any

from fastapi import Request
from fastapi.responses import JSONResponse

from . import ages
from .chapters import chapter_marks, finished_at
from .config import ARCHIVES_DIR
from .db import get_db, get_setting, set_setting
from .households import ADULT_ROLES

_HHMM = re.compile(r"^([01]?\d|2[0-3]):([0-5]\d)$")

# A device that has not reported its saved books for this long no longer counts.
SAVED_BOOKS_MAX_AGE_SECONDS = 60 * 86400
# An unfinished book listened to this recently counts as in progress, however little of it was played.
JUST_PLAYED_SECONDS = 86400


# ---------------------------------------------------------------------------
# Pure logic
# ---------------------------------------------------------------------------


def parse_hhmm(value: str | None) -> int | None:
    """Minutes since midnight for "HH:MM", or None when empty or invalid."""
    if not value:
        return None
    m = _HHMM.match(value.strip())
    return int(m.group(1)) * 60 + int(m.group(2)) if m else None


def in_quiet_window(minute: int, start: int | None, end: int | None) -> bool:
    """True when `minute` (of the day) falls inside start..end. The range may cross midnight."""
    if start is None or end is None or start == end:
        return False
    if start < end:
        return start <= minute < end
    return minute >= start or minute < end


def _local(naive: dt.datetime) -> dt.datetime:
    """A wall-clock time in the server's zone, with the UTC offset that applies on that date."""
    return naive.astimezone()


def quiet_window_end(now: dt.datetime, end: int) -> dt.datetime:
    """The next time the quiet window closes, after `now`.

    Works on wall-clock time and attaches the offset last, so a daylight saving change
    between now and then gives the right instant.
    """
    wall = now.replace(tzinfo=None)
    candidate = wall.replace(hour=end // 60, minute=end % 60, second=0, microsecond=0)
    if candidate <= wall:
        candidate += dt.timedelta(days=1)
    return _local(candidate)


def remaining_seconds(limit_minutes: int | None, used_sec: float) -> float | None:
    """Seconds of listening left today, or None when there is no limit."""
    if not limit_minutes or limit_minutes <= 0:
        return None
    return max(0.0, limit_minutes * 60 - used_sec)


def next_midnight(now: dt.datetime) -> dt.datetime:
    wall = now.replace(tzinfo=None)
    return _local((wall + dt.timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0))


def evaluate_rest(
    now: dt.datetime,
    quiet_start: str | None,
    quiet_end: str | None,
    daily_limit_minutes: int | None,
    used_sec: float,
) -> dict[str, str] | None:
    """Decide whether listening is closed right now. Quiet hours win over the daily limit."""
    start, end = parse_hhmm(quiet_start), parse_hhmm(quiet_end)
    if end is not None and in_quiet_window(now.hour * 60 + now.minute, start, end):
        return {"reason": "quiet_hours", "until": quiet_window_end(now, end).isoformat()}
    left = remaining_seconds(daily_limit_minutes, used_sec)
    if left is not None and left <= 0:
        return {"reason": "daily_limit", "until": next_midnight(now).isoformat()}
    return None


def card_visible(added_at: float, approved: bool, approval_since: float | None) -> bool:
    """With approval on, a card shows when it was approved or was already in the library at the time."""
    if approved:
        return True
    return approval_since is not None and added_at <= approval_since


# ---------------------------------------------------------------------------
# Database-backed helpers
# ---------------------------------------------------------------------------


def init_parental(db: sqlite3.Connection) -> None:
    cols = {c["name"] for c in db.execute("PRAGMA table_info(users)")}
    for name, ddl in (
        ("quiet_start", "TEXT"),
        ("quiet_end", "TEXT"),
        ("daily_limit_minutes", "INTEGER"),
        ("require_approval", "INTEGER NOT NULL DEFAULT 0"),
        ("approval_since", "REAL"),
        ("story_lock", "INTEGER NOT NULL DEFAULT 0"),
        ("story_lock_slug", "TEXT"),
        ("curated", "INTEGER NOT NULL DEFAULT 0"),
        # "YYYY-MM-DD". Only the family's adults and the server admin may read it (routes_children); never logged.
        ("birthday", "TEXT"),
        ("age_filter", "INTEGER NOT NULL DEFAULT 0"),
    ):
        if name not in cols:
            db.execute(f"ALTER TABLE users ADD COLUMN {name} {ddl}")
    # When the server first saw each card. File times are not reliable: a restore or copy resets them.
    db.execute("CREATE TABLE IF NOT EXISTS card_first_seen (card_slug TEXT PRIMARY KEY, first_seen REAL NOT NULL)")
    # A curated child sees only these books, in this order.
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS child_shelf (
            child_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            card_slug TEXT NOT NULL,
            position INTEGER NOT NULL,
            PRIMARY KEY (child_id, card_slug)
        )
        """
    )
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS card_approvals (
            card_slug TEXT PRIMARY KEY,
            approved_by TEXT NOT NULL,
            approved_at REAL NOT NULL
        )
        """
    )


def _is_restricted(user: dict[str, Any]) -> bool:
    # Server admins and household adults are never restricted; only children are.
    return user.get("role") not in ("admin", "parent")


def _is_server_admin(db: sqlite3.Connection, user: dict[str, Any]) -> bool:
    """The server admin, by the flags the caller built `user` with, else by the account itself."""
    if user.get("server_admin") or user.get("is_server_admin") or user.get("role") == "admin":
        return True
    row = db.execute("SELECT is_server_admin, role FROM users WHERE id = ?", (user.get("id"),)).fetchone()
    return bool(row) and (bool(row["is_server_admin"]) or row["role"] == "admin")


def _household_id_of(db: sqlite3.Connection, user_id: str) -> str | None:
    row = db.execute(
        "SELECT household_id FROM household_members WHERE user_id = ? ORDER BY joined_at LIMIT 1", (user_id,)
    ).fetchone()
    return row["household_id"] if row else None


def get_rules(db: sqlite3.Connection, user_id: str) -> dict[str, Any]:
    row = db.execute(
        "SELECT quiet_start, quiet_end, daily_limit_minutes, require_approval, approval_since, "
        "story_lock, story_lock_slug, curated, birthday, age_filter FROM users WHERE id = ?",
        (user_id,),
    ).fetchone()
    return dict(row) if row else {}


def get_shelf(db: sqlite3.Connection, child_id: str) -> list[str]:
    """The child's curated shelf, in order."""
    return [
        r["card_slug"]
        for r in db.execute("SELECT card_slug FROM child_shelf WHERE child_id = ? ORDER BY position, card_slug", (child_id,))
    ]


def set_shelf(db: sqlite3.Connection, child_id: str, slugs: list[str]) -> list[str]:
    """Replace the shelf with `slugs` (duplicates dropped, order kept)."""
    ordered = list(dict.fromkeys(slugs))
    db.execute("DELETE FROM child_shelf WHERE child_id = ?", (child_id,))
    db.executemany(
        "INSERT INTO child_shelf (child_id, card_slug, position) VALUES (?, ?, ?)",
        [(child_id, slug, i) for i, slug in enumerate(ordered)],
    )
    return ordered


def add_to_shelf(db: sqlite3.Connection, child_id: str, slug: str) -> list[str]:
    """Put a book at the end of the shelf; one already there stays where it is."""
    # After the highest position, not the count: removing a book leaves a gap.
    db.execute(
        "INSERT OR IGNORE INTO child_shelf (child_id, card_slug, position) "
        "SELECT ?, ?, COALESCE(MAX(position) + 1, 0) FROM child_shelf WHERE child_id = ?",
        (child_id, slug, child_id),
    )
    return get_shelf(db, child_id)


def remove_from_shelf(db: sqlite3.Connection, child_id: str, slug: str) -> list[str]:
    """Take a book off the shelf, the others keep their order; one that isn't there changes nothing."""
    db.execute("DELETE FROM child_shelf WHERE child_id = ? AND card_slug = ?", (child_id, slug))
    return get_shelf(db, child_id)


def age_shelves(db: sqlite3.Connection, user: dict[str, Any], cards: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """[{childId, name, slugs}]: which of `cards` (what this user is being shown) suit each child's age.

    A child gets one entry, for themselves, unless a parent picked their books by hand (story lock or curated shelf).
    An adult gets one per child of their active household. It needs a birthday, not the age filter; an entry with no
    books is left out. Neither the birthday nor the age is part of the answer.
    """
    household_id = user.get("household_id")
    if not household_id:
        return []
    if user.get("household_role") == "kid":
        rows = db.execute(
            "SELECT id, username, birthday FROM users WHERE id = ? AND story_lock = 0 AND curated = 0", (user["id"],)
        ).fetchall()
    elif user.get("household_role") in ADULT_ROLES:
        rows = db.execute(
            """
            SELECT u.id, u.username, u.birthday FROM household_members m JOIN users u ON u.id = m.user_id
            WHERE m.household_id = ? AND m.role = 'kid' AND u.is_active = 1
            ORDER BY u.username COLLATE NOCASE, u.id
            """,
            (household_id,),
        ).fetchall()
    else:
        return []
    out = []
    for row in rows:
        born = ages.parse_birthday(row["birthday"])
        if not born:
            continue
        age = ages.age_on(born, ages.today())
        slugs = [c["slug"] for c in cards if ages.fits(c, age)]
        if slugs:
            out.append({"childId": row["id"], "name": row["username"], "slugs": slugs})
    return out


def _in_progress(card: dict[str, Any], progress: sqlite3.Row) -> bool:
    """`isInProgress` of the web app (frontend/src/lib/cards.ts) for a stored progress row.

    Two additions. Playback marks a row finished at the end of any track, so a row marked finished at the end of a track
    that is not the last still counts as in progress. Without that an outgrown book would vanish between two tracks.
    And an unfinished book played in the last day counts from its first second, so going back to the start of one does
    not make it vanish while it plays.
    """
    track = int(progress["track_num"])
    position = float(progress["position_sec"])
    if not progress["is_finished"]:
        return track > 1 or position >= 30 or time.time() - progress["updated_at"] < JUST_PLAYED_SECONDS
    tracks = card.get("tracks") or []
    if card.get("customOrder") and chapter_marks(card):
        # A rearranged one-file book ends where its last chapter shown ends, which may be anywhere in the file.
        return not finished_at(card, position, float(progress["total_sec"]))
    if not tracks or track >= int(tracks[-1].get("num") or 0):
        return False
    # The row's total is that track's length (an Audiobookshelf app stores the whole book's) and it is at its end.
    duration = next((float(t.get("duration") or 0) for t in tracks if int(t.get("num") or 0) == track), 0.0)
    total = float(progress["total_sec"])
    return duration > 0 and abs(total - duration) <= 2 and position >= total - 2


def local_midnight_ts(now: dt.datetime) -> float:
    return _local(now.replace(tzinfo=None, hour=0, minute=0, second=0, microsecond=0)).timestamp()


def listened_today_sec(db: sqlite3.Connection, user_id: str, now: dt.datetime) -> float:
    """How much of today's listening time is used up: all of it, except what a parent played for them without counting it."""
    row = db.execute(
        "SELECT COALESCE(SUM(MAX(listen_sec - off_limit_sec, 0)), 0) AS s FROM play_sessions WHERE user_id = ? AND last_at >= ?",
        (user_id, local_midnight_ts(now)),
    ).fetchone()
    return float(row["s"]) if row else 0.0


def rest_status(user: dict[str, Any], now: dt.datetime | None = None) -> dict[str, str] | None:
    """None when the user may listen now, else {"reason", "until"}."""
    if not _is_restricted(user):
        return None
    now = now or dt.datetime.now().astimezone()
    with get_db() as db:
        rules = get_rules(db, user["id"])
        if not rules or (not rules["quiet_start"] and not rules["daily_limit_minutes"]):
            return None
        used = listened_today_sec(db, user["id"], now) if rules["daily_limit_minutes"] else 0.0
    return evaluate_rest(now, rules["quiet_start"], rules["quiet_end"], rules["daily_limit_minutes"], used)


class RestBlocked(Exception):
    def __init__(self, status: dict[str, str]):
        self.status = status


def enforce_rest(user: dict[str, Any]) -> None:
    """Raise RestBlocked (an HTTP 403) when this user may not listen right now."""
    blocked = rest_status(user)
    if blocked:
        raise RestBlocked(blocked)


async def rest_blocked_handler(_request: Request, exc: RestBlocked) -> JSONResponse:
    return JSONResponse(status_code=403, content={"detail": "rest", **exc.status})


def record_first_seen(cards: list[dict[str, Any]], now: float | None = None) -> None:
    """Remember when each card first appeared. Called after every library scan.

    The first run on an existing library backfills the cards already there with their file time
    (once, guarded by a setting); after that a card that shows up for the first time gets `now`.
    """
    now = now or time.time()
    with get_db() as db:
        done = get_setting(db, "first_seen_backfilled", "0") == "1"
        known = {r["card_slug"] for r in db.execute("SELECT card_slug FROM card_first_seen")}
        missing = [c for c in cards if c["slug"] not in known]
        from .sharing import on_scan

        # Cards that show up after the first scan are new; share them with households that want new cards.
        on_scan(db, cards, [c["slug"] for c in missing] if done else [])
        if not missing and done:
            return
        rows = []
        for c in missing:
            when = now
            if not done:
                archive = ARCHIVES_DIR / c.get("archiveName", "")
                when = min(now, archive.stat().st_ctime) if archive.is_file() else now
            rows.append((c["slug"], when))
        db.executemany("INSERT OR IGNORE INTO card_first_seen (card_slug, first_seen) VALUES (?, ?)", rows)
        set_setting(db, "first_seen_backfilled", "1")


def _first_seen(db: sqlite3.Connection) -> dict[str, float]:
    return {r["card_slug"]: r["first_seen"] for r in db.execute("SELECT card_slug, first_seen FROM card_first_seen")}


class CardFilter:
    """Which cards one user may see. Built once per request.

    Everyone sees only the cards shared with their household (see sharing.py), a server admin
    with a household included. Someone with no household sees nothing, so an adult who was
    removed from their family does not fall back to the whole library; only a server admin
    without a household has no limit. On top of that, a child with a story lock sees only that book; a curated child
    only the shelf, in shelf order; otherwise the approval rule applies, and so does the age filter: a book must pass
    both. The age filter removes nothing from a story lock or a shelf, which a parent picked by hand. A book the child
    has outgrown stays while it is in progress or saved on one of their devices; one that is too old for them or has no
    readable age never does. `all_access` is for a parent-unlocked child session browsing the household's whole library
    (the caller asks for it with `?all=1`); it never goes beyond what the household has been given.
    """

    def __init__(self, user: dict[str, Any], all_access: bool = False):
        self.active = False
        self.household_id: str | None = None
        # Slugs the household sees. None only for a server admin with no household (no limit); no household otherwise is an empty set.
        self._shared: set[str] | None = None
        self._autos_pending = False
        self.mode: str | None = None  # "story_lock", "curated", "approval"
        self.since: float | None = None
        self.approved: set[str] = set()
        self.seen: dict[str, float] = {}
        self.only: set[str] | None = None
        self.order: list[str] = []
        self.shelf: set[str] = set()
        self.curated = False  # the child has a shelf, whether or not this request is limited to it
        self.age_limited = False  # only books whose age range includes `age`
        self.age: int | None = None  # None while limited (no usable birthday) hides every book
        # What keeps an outgrown book: the child's progress rows and saved books. Read only when age-limited.
        self.progress: dict[str, sqlite3.Row] = {}
        self.saved: set[str] = set()
        with get_db() as db:
            self.household_id = user.get("household_id") or _household_id_of(db, user["id"])
            if self.household_id:
                from .sharing import needs_library, visible_slugs

                self._autos_pending = needs_library(db, self.household_id)
                self._shared = visible_slugs(db, self.household_id)
                self.active = True
            elif not _is_server_admin(db, user):
                self._shared = set()
                self.active = True
        if not _is_restricted(user):
            return
        with get_db() as db:
            rules = get_rules(db, user["id"])
            if rules and rules["curated"]:
                self.curated = True
                self.order = get_shelf(db, user["id"])
                self.shelf = set(self.order)
            if all_access and user.get("parent_unlocked"):
                return
            if rules and rules["story_lock"]:
                self.active, self.mode = True, "story_lock"
                self.only = {rules["story_lock_slug"]} if rules["story_lock_slug"] else set()
                self.order = []
            elif rules and rules["curated"]:
                self.active, self.mode = True, "curated"
                self.only = set(self.order)
            elif rules and rules["require_approval"]:
                self.active, self.mode = True, "approval"
                self.since = rules["approval_since"]
                hid = user.get("household_id") or _household_id_of(db, user["id"])
                self.approved = {
                    r["card_slug"]
                    for r in db.execute("SELECT card_slug FROM household_approvals WHERE household_id = ?", (hid,))
                }
                self.seen = _first_seen(db)
            # Kept apart from `mode`, so it combines with approval.
            if rules and rules["age_filter"] and self.mode not in ("story_lock", "curated"):
                self.active = self.age_limited = True
                born = ages.parse_birthday(rules["birthday"])
                self.age = ages.age_on(born, ages.today()) if born else None
                if self.age is not None:
                    self.progress = {
                        r["card_slug"]: r
                        for r in db.execute(
                            "SELECT card_slug, track_num, position_sec, total_sec, is_finished, updated_at FROM playback_progress WHERE user_id = ?",
                            (user["id"],),
                        )
                    }
                    self.saved = {
                        r["card_slug"]
                        for r in db.execute(
                            "SELECT card_slug FROM device_saved_books WHERE user_id = ? AND updated_at >= ?",
                            (user["id"], time.time() - SAVED_BOOKS_MAX_AGE_SECONDS),
                        )
                    }

    def shared_slugs(self) -> set[str] | None:
        """What the household sees: None for a server admin without a household (no limit), an empty set for anyone else
        without one. Automatic collections need the library."""
        if self._autos_pending and self.household_id:
            from .archives import build_library
            from .sharing import visible_slugs

            with get_db() as db:
                self._shared = visible_slugs(db, self.household_id, build_library)
            self._autos_pending = False
        return self._shared

    def is_shared(self, slug: str) -> bool:
        """True when the card is shared with the user's household (always true for a server admin without a household)."""
        shared = self.shared_slugs()
        return shared is None or slug in shared

    def allows(self, card: dict[str, Any]) -> bool:
        if not self.is_shared(card["slug"]):
            return False
        if self.age_limited and not self._age_allows(card):
            return False
        if self.mode is None:
            return True
        if self.only is not None:
            return card["slug"] in self.only
        # A card with no first-seen record is brand new (the scan has not run yet), so it is not visible.
        return card_visible(self.seen.get(card["slug"], float("inf")), card["slug"] in self.approved, self.since)

    def _age_allows(self, card: dict[str, Any]) -> bool:
        if self.age is None:
            return False
        found = ages.parse_age((card.get("card") or {}).get("AgeRange"))
        if found is None or found[0] > self.age:
            return False
        if found[1] >= self.age:
            return True
        # Outgrown: kept only if the child has started it or saved it.
        progress = self.progress.get(card["slug"])
        return card["slug"] in self.saved or (progress is not None and _in_progress(card, progress))

    def refusal(self, card: dict[str, Any]) -> str | None:
        """Why a card is off limits because of a lock or the shelf (for a 403); None otherwise."""
        if self.allows(card):
            return None
        if not self.is_shared(card["slug"]):
            # Not shared with this household: indistinguishable from a card that does not exist.
            return None
        if self.mode == "story_lock":
            return "Locked to one audiobook"
        if self.mode == "curated":
            return "Not on your shelf"
        return None

    def apply(self, cards: list[dict[str, Any]]) -> list[dict[str, Any]]:
        if not self.active:
            return cards
        if self._autos_pending:
            # Shared automatic collections follow the library as given here.
            from .sharing import visible_slugs

            with get_db() as db:
                self._shared = visible_slugs(db, self.household_id, lambda: cards)
            self._autos_pending = False
        kept = [c for c in cards if self.allows(c)]
        if self.mode == "curated":
            rank = {slug: i for i, slug in enumerate(self.order)}
            kept.sort(key=lambda c: rank.get(c["slug"], len(rank)))
        return kept


def wants_all(user: dict[str, Any], request: Request) -> bool:
    """True when a parent-unlocked child session asks to browse everything (`?all=1`)."""
    return bool(user.get("parent_unlocked")) and request.query_params.get("all") == "1"


def filter_cards(user: dict[str, Any], cards: list[dict[str, Any]], all_access: bool = False) -> list[dict[str, Any]]:
    return CardFilter(user, all_access).apply(cards)


def card_allowed(user: dict[str, Any], card: dict[str, Any], all_access: bool = False) -> bool:
    return CardFilter(user, all_access).allows(card)


def check_card(
    user: dict[str, Any], card: dict[str, Any] | None, detail: str = "Card not found", all_access: bool = False
) -> dict[str, Any]:
    """The card, or an HTTP error: 404 when missing or unapproved, 403 when a story lock or the shelf rules it out."""
    from fastapi import HTTPException

    if not card:
        raise HTTPException(status_code=404, detail=detail)
    flt = CardFilter(user, all_access)
    why = flt.refusal(card)
    if why:
        raise HTTPException(status_code=403, detail=why)
    if not flt.allows(card):
        raise HTTPException(status_code=404, detail=detail)
    return card


def pending_approvals(db: sqlite3.Connection, cards: list[dict[str, Any]], household_id: str | None) -> list[dict[str, Any]]:
    """Cards that came in after approval was turned on for at least one of the household's kids and are not approved yet."""
    if not household_id:
        return []
    since = db.execute(
        """
        SELECT MIN(u.approval_since) AS t FROM users u
        JOIN household_members m ON m.user_id = u.id AND m.household_id = ? AND m.role = 'kid'
        WHERE u.require_approval = 1 AND u.is_active = 1
        """,
        (household_id,),
    ).fetchone()["t"]
    if since is None:
        return []
    from .sharing import household_cards

    cards = household_cards(db, household_id, cards)
    approved = {
        r["card_slug"]
        for r in db.execute("SELECT card_slug FROM household_approvals WHERE household_id = ?", (household_id,))
    }
    seen = _first_seen(db)
    out = []
    for c in cards:
        added = seen.get(c["slug"], time.time())
        if c["slug"] not in approved and added > since:
            out.append(
                {
                    "slug": c["slug"],
                    "title": (c.get("card") or {}).get("Title") or c["slug"],
                    "author": (c.get("card") or {}).get("Author") or "",
                    "coverUrl": c.get("coverUrl") or "",
                    "addedAt": added,
                }
            )
    out.sort(key=lambda x: x["addedAt"], reverse=True)
    return out


def approve_card(db: sqlite3.Connection, household_id: str, slug: str, admin_id: str) -> None:
    db.execute(
        "INSERT OR REPLACE INTO household_approvals (household_id, card_slug, approved_by, approved_at) VALUES (?, ?, ?, ?)",
        (household_id, slug, admin_id, time.time()),
    )


def ensure_listenable(user: dict[str, Any], slug: str, all_access: bool = False) -> None:
    """Gate before any audio is served: rest rules first, then the lock, the shelf and card approval.

    A book outside a story lock or the shelf is refused with a 403 saying why; an unapproved card looks missing.
    """
    from .archives import get_card_by_slug

    enforce_rest(user)
    check_card(user, get_card_by_slug(slug), "Audio track not found", all_access)
