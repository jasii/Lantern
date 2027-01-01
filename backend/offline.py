"""Offline downloads: the per-child rule, the manifest of what a device may keep, and syncing listening done offline.

Rule per child, `offline_mode` on the user (NULL = the default): "off" nothing, "shelf" the child's shelf,
"picked" only the books in `child_offline_cards`, "all" every book the child may play. The default is "shelf" for a
curated child and "all" otherwise. A child who is not curated has no shelf, so for them "shelf" means everything
they can play. A child can never download beyond what they may play: sharing, story lock, shelf, approval and the age
filter apply first. Adults (and the server admin) may download anything they can play.
"""
from __future__ import annotations

import datetime as dt
import hashlib
import json
import math
import sqlite3
import time
from typing import Any

from . import loudness
from .card_overrides import apply_track_titles
from .chapters import chapterize, chapter_marks, finished_at, from_stored, to_stored
from .db import get_db
from .limits import MAX_SECONDS
from .parental import (
    SAVED_BOOKS_MAX_AGE_SECONDS,
    CardFilter,
    _is_restricted,
    get_rules,
    get_shelf,
    listened_today_sec,
    remaining_seconds,
)
from .plays import record_listen

OFFLINE_MODES = ("off", "shelf", "picked", "all")
MANIFEST_DAYS = 7
MAX_EVENTS = 500
MAX_SAVED_BOOKS = 2000
MAX_SAVED_DEVICES = 20
CLOCK_SKEW_SECONDS = 300
MAX_AGE_SECONDS = 90 * 86400
SECONDS_SLACK = 2.0
# Chunks of one card listened within this gap of each other are one play.
SESSION_GAP_SECONDS = 600


def init_offline(db: sqlite3.Connection) -> None:
    if not any(c["name"] == "offline_mode" for c in db.execute("PRAGMA table_info(users)")):
        db.execute("ALTER TABLE users ADD COLUMN offline_mode TEXT")
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS child_offline_cards (
            child_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            card_slug TEXT NOT NULL,
            PRIMARY KEY (child_id, card_slug)
        );
        CREATE TABLE IF NOT EXISTS offline_events (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            event_id TEXT NOT NULL,
            device_id TEXT NOT NULL DEFAULT '',
            card_slug TEXT NOT NULL,
            received_at REAL NOT NULL,
            PRIMARY KEY (user_id, event_id)
        );
        -- The books each person has saved on each of their devices, as that device last reported them.
        CREATE TABLE IF NOT EXISTS device_saved_books (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL,
            card_slug TEXT NOT NULL,
            updated_at REAL NOT NULL,
            PRIMARY KEY (user_id, device_id, card_slug)
        );
        """
    )
    for col in ("started_at", "ended_at"):
        if not any(c["name"] == col for c in db.execute("PRAGMA table_info(offline_events)")):
            db.execute(f"ALTER TABLE offline_events ADD COLUMN {col} REAL")


# ---------------------------------------------------------------------------
# The rule
# ---------------------------------------------------------------------------


def get_offline(db: sqlite3.Connection, child_id: str) -> tuple[str, list[str]]:
    """(effective mode, picked slugs) for a child."""
    row = db.execute("SELECT offline_mode, curated FROM users WHERE id = ?", (child_id,)).fetchone()
    mode = row["offline_mode"] if row and row["offline_mode"] in OFFLINE_MODES else None
    if mode is None:
        mode = "shelf" if row and row["curated"] else "all"
    picked = [r["card_slug"] for r in db.execute("SELECT card_slug FROM child_offline_cards WHERE child_id = ? ORDER BY card_slug", (child_id,))]
    return mode, picked


def set_offline_cards(db: sqlite3.Connection, child_id: str, slugs: list[str]) -> list[str]:
    ordered = sorted(set(slugs))
    db.execute("DELETE FROM child_offline_cards WHERE child_id = ?", (child_id,))
    db.executemany("INSERT INTO child_offline_cards (child_id, card_slug) VALUES (?, ?)", [(child_id, s) for s in ordered])
    return ordered


def save_device_books(db: sqlite3.Connection, user_id: str, device_id: str, slugs: list[str]) -> None:
    """Replace what one device of this person has saved (an empty list clears it).

    Reports too old to count are dropped, and only the newest MAX_SAVED_DEVICES devices are kept."""
    now = time.time()
    device_id = device_id[:100]
    db.execute(
        "DELETE FROM device_saved_books WHERE user_id = ? AND (device_id = ? OR updated_at < ?)",
        (user_id, device_id, now - SAVED_BOOKS_MAX_AGE_SECONDS),
    )
    db.executemany(
        "INSERT INTO device_saved_books (user_id, device_id, card_slug, updated_at) VALUES (?, ?, ?, ?)",
        [(user_id, device_id, slug, now) for slug in list(dict.fromkeys(slugs))[:MAX_SAVED_BOOKS]],
    )
    db.execute(
        """
        DELETE FROM device_saved_books WHERE user_id = ? AND device_id NOT IN (
            SELECT device_id FROM device_saved_books WHERE user_id = ?
            GROUP BY device_id ORDER BY MAX(updated_at) DESC, device_id LIMIT ?
        )
        """,
        (user_id, user_id, MAX_SAVED_DEVICES),
    )


# ---------------------------------------------------------------------------
# Manifest
# ---------------------------------------------------------------------------


def allowed_cards(user: dict[str, Any], library: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """The cards this user may download, in the order they see them."""
    cards = CardFilter(user).apply(library)
    if not _is_restricted(user):
        return cards
    with get_db() as db:
        mode, picked = get_offline(db, user["id"])
        shelf = set(get_shelf(db, user["id"]))
        curated = bool(get_rules(db, user["id"]).get("curated"))
    if mode == "off":
        return []
    if mode == "picked":
        return [c for c in cards if c["slug"] in set(picked)]
    if mode == "shelf" and curated:
        return [c for c in cards if c["slug"] in shelf]
    return cards


def _file_url(track: dict[str, Any]) -> str:
    return track.get("audioUrl") or ""


def manifest_card(card: dict[str, Any], chapters: bool = False, gain: float | None = None) -> dict[str, Any]:
    meta = card.get("card") or {}
    files = [
        {"n": t.get("num"), "url": _file_url(t), "sizeBytes": t.get("bytes") or None}
        for t in (card.get("tracks") or [])
    ]
    shown = apply_track_titles(chapterize(card) if chapters else card)
    tracks = []
    for t in shown.get("tracks") or []:
        entry = {
            "n": t.get("num"),
            "title": t.get("title") or "",
            "url": _file_url(t),
            "duration": float(t.get("duration") or 0),
            "startSec": t.get("startSec"),
            "endSec": t.get("endSec"),
            "sizeBytes": t.get("bytes") or None,
        }
        if t.get("iconUrl") and (card.get("source") == "audiobookshelf" or t.get("iconChosen")):
            entry["iconUrl"] = t["iconUrl"]
        tracks.append(entry)
    sizes = [f["sizeBytes"] for f in files]
    chosen = [t.get("iconUrl") if t.get("iconChosen") else None for t in shown.get("tracks") or []]
    # An age looked up in the store is left out: learning one must never make a phone download the audio again.
    hashed = {**meta, "AgeRange": card.get("ageBeforeStore")} if card.get("ageFromStore") else meta
    version = hashlib.sha1(
        json.dumps(
            [
                meta.get("Title"), card.get("coverUrl"), files, [t["duration"] for t in tracks], chapter_marks(card),
                # Shown details too, so an edit or a new card ID re-syncs the offline copies.
                [hashed.get(k) for k in ("Author", "Description", "Category", "AgeRange", "Languages", "CardID")],
                # Renamed tracks (leave out when none, so other versions hold).
                *([sorted((card.get("trackTitles") or {}).items())] if card.get("trackTitles") else []),
                # A refreshed podcast card has other tracks, even when their sizes happen to match.
                *([meta["TracksChangedAt"]] if meta.get("TracksChangedAt") else []),
                # Audiobookshelf track icons are chosen by hand; leave them out when none are set so other versions hold.
                *([[t.get("iconUrl") for t in shown.get("tracks") or []]] if any(t.get("iconUrl") for t in shown.get("tracks") or []) and card.get("source") == "audiobookshelf" else []),
                # Icons chosen over an uploaded card's own, likewise.
                *([chosen] if any(chosen) else []),
            ],
            sort_keys=True,
        ).encode()
    ).hexdigest()[:16]
    return {
        "slug": card["slug"],
        "cardId": meta.get("CardID") or "",
        "title": meta.get("Title") or card["slug"],
        "author": meta.get("Author") or "",
        "version": version,
        # How much louder (+) or quieter (-) the apps may play the book to even out the volume. Not part of the version:
        # a measurement must never make a phone download the audio again.
        "gainDb": gain,
        "coverUrl": card.get("coverUrl") or "",
        "sizeBytes": sum(sizes) if sizes and all(sizes) else None,
        "files": files,
        "tracks": tracks,
    }


def rules_block(user: dict[str, Any], now: dt.datetime | None = None) -> dict[str, Any]:
    now = now or dt.datetime.now().astimezone()
    out: dict[str, Any] = {
        "restricted": False,
        "dailyLimitMinutes": None,
        "quietStart": None,
        "quietEnd": None,
        "storyLock": False,
        "storyLockSlug": None,
        "curated": False,
        "remainingTodaySeconds": None,
        "listenedTodaySeconds": 0.0,
        "serverTime": now.timestamp(),
        "timezone": now.tzname() or "",
        "utcOffsetMinutes": int((now.utcoffset() or dt.timedelta()).total_seconds() // 60),
    }
    if not _is_restricted(user):
        return out
    from .parental import local_midnight_ts

    with get_db() as db:
        r = get_rules(db, user["id"])
        used = listened_today_sec(db, user["id"], now)
    left = remaining_seconds(r.get("daily_limit_minutes"), used)
    out.update(
        restricted=True,
        dailyLimitMinutes=r.get("daily_limit_minutes"),
        quietStart=r.get("quiet_start"),
        quietEnd=r.get("quiet_end"),
        storyLock=bool(r.get("story_lock")),
        storyLockSlug=r.get("story_lock_slug"),
        curated=bool(r.get("curated")),
        remainingTodaySeconds=left,
        listenedTodaySeconds=used,
        todayStartsAt=local_midnight_ts(now),
    )
    return out


def build_manifest(user: dict[str, Any], library: list[dict[str, Any]], chapters: bool = False) -> dict[str, Any]:
    now = time.time()
    offline: dict[str, Any] = {"mode": "all"}
    if _is_restricted(user):
        with get_db() as db:
            mode, picked = get_offline(db, user["id"])
        offline = {"mode": mode, "picked": picked if mode == "picked" else []}
    cards = allowed_cards(user, library)
    with get_db() as db:
        gain_map = loudness.gains(db, cards)
    return {
        "generatedAt": now,
        "validUntil": now + MANIFEST_DAYS * 86400,
        "rules": rules_block(user),
        "offline": offline,
        "cards": [manifest_card(c, chapters, gain_map.get(c["slug"])) for c in cards],
    }


# ---------------------------------------------------------------------------
# Sync
# ---------------------------------------------------------------------------


def _number(value: Any) -> float:
    try:
        return float(value or 0)
    except ValueError:
        return 0.0


def _seconds(value: float) -> float:
    """Epoch seconds; a value in milliseconds is accepted too."""
    return value / 1000.0 if value > 1e11 else value


def sync_events(
    user: dict[str, Any], device_id: str, events: list[dict[str, Any]], library: list[dict[str, Any]], chapters: bool = False
) -> dict[str, Any]:
    """Apply a batch of offline listening events. Each is idempotent by (user, event id)."""
    by_slug = {c["slug"]: c for c in library}
    flt = CardFilter(user)
    now = time.time()
    accepted, duplicates, rejected = 0, 0, []
    ordered = sorted(events, key=lambda e: _seconds(float(e.get("endedAt") or 0)))
    with get_db() as db:
        for ev in ordered:
            eid = str(ev.get("id") or "")

            def reject(reason: str) -> None:
                rejected.append({"id": eid, "reason": reason})

            if not eid or len(eid) > 100:
                reject("bad_id")
                continue
            if db.execute("SELECT 1 FROM offline_events WHERE user_id = ? AND event_id = ?", (user["id"], eid)).fetchone():
                duplicates += 1
                continue
            # Only whether the card is shared with the household is checked, not the story lock, shelf or picked
            # list as they are now: the listening already happened, and the device enforces those rules offline.
            card = by_slug.get(str(ev.get("slug") or ""))
            if not card or not flt.is_shared(card["slug"]):
                reject("unknown_card")
                continue
            try:
                track = int(ev.get("track"))
                position = float(ev.get("position") or 0)
                seconds = float(ev.get("seconds") or 0)
                started = _seconds(float(ev.get("startedAt")))
                ended = _seconds(float(ev.get("endedAt")))
            except (TypeError, ValueError, OverflowError):
                reject("bad_event")
                continue
            if not all(math.isfinite(v) for v in (position, seconds, started, ended)):
                reject("bad_event")
                continue
            if seconds < 0 or not 0 <= position <= MAX_SECONDS or track < 1:
                reject("bad_event")
                continue
            if ended < started:
                reject("bad_time")
                continue
            if ended > now + CLOCK_SKEW_SECONDS:
                reject("future")
                continue
            if ended < now - MAX_AGE_SECONDS:
                reject("too_old")
                continue
            if seconds > ended - started + SECONDS_SLACK:
                reject("too_long")
                continue
            shown = chapterize(card) if chapters else card
            tracks = shown.get("tracks") or []
            match = next((t for t in tracks if int(t.get("num") or 0) == track), None)
            if not match:
                reject("bad_track")
                continue
            duration = float(match.get("duration") or 0)
            if duration > 0 and seconds > duration + SECONDS_SLACK:
                reject("longer_than_track")
                continue
            if duration > 0:
                position = min(position, duration)
            stored = to_stored(card, track, position) if chapters else (track, position)
            if stored is None:
                reject("bad_track")
                continue
            stored_track, stored_pos = stored
            file_track = next((t for t in card.get("tracks") or [] if int(t.get("num") or 0) == stored_track), None)
            total = float((file_track or match).get("duration") or 0)

            # Two accepted events from one device cannot cover the same time: that would count the same minutes twice.
            if db.execute(
                "SELECT 1 FROM offline_events WHERE user_id = ? AND device_id = ? AND started_at < ? AND ended_at > ?",
                (user["id"], device_id[:100], ended - 1.0, started + 1.0),
            ).fetchone():
                reject("overlap")
                continue
            inserted = db.execute(
                "INSERT OR IGNORE INTO offline_events (user_id, event_id, device_id, card_slug, received_at, started_at, ended_at) "
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                (user["id"], eid, device_id[:100], card["slug"], now, started, ended),
            )
            if inserted.rowcount == 0:  # the same id arrived at the same time from another request
                duplicates += 1
                continue
            if seconds > 0:
                record_listen(
                    db,
                    user=user,
                    session_key=f"offline:{device_id[:100]}:{card['slug']}",
                    card_slug=card["slug"],
                    card_title=(card.get("card") or {}).get("Title") or "",
                    track_num=stored_track,
                    client_name="Offline",
                    ip_address="",
                    listen_sec=seconds,
                    now=ended,
                    device_name=device_id[:100],
                    join_after=started - SESSION_GAP_SECONDS,
                )
            current = db.execute(
                "SELECT updated_at FROM playback_progress WHERE user_id = ? AND card_slug = ?", (user["id"], card["slug"])
            ).fetchone()
            # Track numbers from before a podcast card was refreshed no longer mean the same episode.
            changed = _number((card.get("card") or {}).get("TracksChangedAt"))
            if ended > changed and (not current or ended > float(current["updated_at"])):
                db.execute(
                    """
                    INSERT INTO playback_progress
                    (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(user_id, card_slug) DO UPDATE SET
                        track_num = excluded.track_num, position_sec = excluded.position_sec,
                        total_sec = excluded.total_sec, is_finished = excluded.is_finished, updated_at = excluded.updated_at
                    """,
                    (
                        user["id"], card["slug"], stored_track, stored_pos, total,
                        int(total > 0 and finished_at(card, stored_pos, total)), ended,
                    ),
                )
            accepted += 1
    return {"accepted": accepted, "duplicates": duplicates, "rejected": rejected}
