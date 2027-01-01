"""Admin library statistics: what is on disk, by category, language and length."""

from __future__ import annotations

import threading
import time
from typing import Any

from fastapi import APIRouter, Depends

from . import loudness
from .archives import build_library
from .auth import require_admin
from .collection_store import final_by_slug
from .config import ARCHIVES_DIR
from .db import get_db
from .routes_library import normalize_languages

router = APIRouter(tags=["library-stats"])

CACHE_TTL = 60.0
_cache: dict[str, Any] = {"at": 0.0, "sig": None, "data": None}
_cache_lock = threading.Lock()

UNCATEGORIZED = "uncategorized"
UNKNOWN = "unknown"

BUCKETS = [
    ("under10", "Under 10 min", 0, 10 * 60),
    ("10to30", "10 to 30 min", 10 * 60, 30 * 60),
    ("30to60", "30 to 60 min", 30 * 60, 60 * 60),
    ("1to2h", "1 to 2 hours", 60 * 60, 2 * 60 * 60),
    ("over2h", "2 hours or more", 2 * 60 * 60, float("inf")),
]


def _bucket(sec: float) -> str:
    return next(key for key, _, lo, hi in BUCKETS if lo <= sec < hi)


def compute_stats(cards: list[dict[str, Any]], collections: dict[str, list[str]], n_collections: int, now: float | None = None) -> dict[str, Any]:
    now = now or time.time()
    rows = []
    for c in cards:
        meta = c.get("card") or {}
        tracks = c.get("tracks") or []
        dur = sum(float(t.get("duration") or 0) for t in tracks)
        archive = ARCHIVES_DIR / (c.get("archiveName") or "")
        try:
            added = archive.stat().st_ctime if c.get("archiveName") else 0.0
        except OSError:
            added = 0.0
        rows.append(
            {
                "slug": c["slug"],
                "title": meta.get("Title") or c["slug"],
                "author": meta.get("Author") or "",
                "category": (meta.get("Category") or "").strip().lower() or UNCATEGORIZED,
                "languages": normalize_languages(meta.get("Languages")) or [UNKNOWN],
                "duration": dur,
                "tracks": len(tracks),
                "size": int(c.get("archiveSize") or 0),
                "hasCover": bool(c.get("coverUrl")),
                "missingAudio": not tracks or any(not (t.get("audioMember") or (c.get("source") == "audiobookshelf" and t.get("audioUrl"))) for t in tracks),
                "added": added,
            }
        )

    total_dur = sum(r["duration"] for r in rows)
    categories: dict[str, dict[str, Any]] = {}
    languages: dict[str, dict[str, Any]] = {}
    matrix: dict[str, dict[str, int]] = {}
    buckets = {key: {"key": key, "label": label, "cards": 0, "duration": 0.0} for key, label, _, _ in BUCKETS}
    for r in rows:
        cat = categories.setdefault(r["category"], {"name": r["category"], "cards": 0, "tracks": 0, "duration": 0.0, "size": 0})
        cat["cards"] += 1
        cat["tracks"] += r["tracks"]
        cat["duration"] += r["duration"]
        cat["size"] += r["size"]
        for lang in r["languages"]:
            lg = languages.setdefault(lang, {"code": lang, "cards": 0, "duration": 0.0})
            lg["cards"] += 1
            lg["duration"] += r["duration"]
            cell = matrix.setdefault(r["category"], {})
            cell[lang] = cell.get(lang, 0) + 1
        b = buckets[_bucket(r["duration"])]
        b["cards"] += 1
        b["duration"] += r["duration"]

    def brief(r: dict[str, Any]) -> dict[str, Any]:
        return {"slug": r["slug"], "title": r["title"], "duration": r["duration"], "tracks": r["tracks"]}

    timed = sorted((r for r in rows if r["duration"] > 0), key=lambda r: r["duration"])
    in_coll = sum(1 for r in rows if collections.get(r["slug"]))
    has_dates = any(r["added"] for r in rows)

    return {
        "generatedAt": now,
        "totals": {
            "cards": len(rows),
            "tracks": sum(r["tracks"] for r in rows),
            "duration": total_dur,
            "size": sum(r["size"] for r in rows),
            "avgDuration": total_dur / len(rows) if rows else 0.0,
        },
        "categories": sorted(categories.values(), key=lambda x: -x["cards"]),
        "languages": sorted(languages.values(), key=lambda x: -x["cards"]),
        "matrix": matrix,
        "buckets": list(buckets.values()),
        "longest": [brief(r) for r in reversed(timed[-5:])],
        "shortest": [brief(r) for r in timed[:5]],
        "collections": {"count": n_collections, "cardsIn": in_coll, "cardsOut": len(rows) - in_coll},
        "problems": {
            "missingAudio": [brief(r) for r in rows if r["missingAudio"]],
            "zeroDuration": [brief(r) for r in rows if r["duration"] <= 0],
            "missingCover": [brief(r) for r in rows if not r["hasCover"]],
        },
        # Cards an admin still has to file: "" for the detail that is missing.
        "missingDetails": [
            {
                **brief(r),
                "author": r["author"],
                "category": "" if r["category"] == UNCATEGORIZED else r["category"],
                "language": "" if UNKNOWN in r["languages"] else r["languages"][0],
            }
            for r in sorted(rows, key=lambda r: r["title"].casefold())
            if r["category"] == UNCATEGORIZED or UNKNOWN in r["languages"]
        ],
        "recent": (
            {
                "last7": sum(1 for r in rows if r["added"] >= now - 7 * 86400),
                "last30": sum(1 for r in rows if r["added"] >= now - 30 * 86400),
            }
            if has_dates
            else None
        ),
    }


@router.get("/api/admin/library/stats")
def library_stats(admin: dict[str, Any] = Depends(require_admin)):
    cards = build_library()
    with get_db() as db:
        collections = final_by_slug(db, cards)
        n_collections = len({name for names in collections.values() for name in names})
        # How far the loudness measuring has got; not cached, so it moves while the books are measured.
        measured = loudness.counts(db, cards)
    # The edited details are part of the key, so a card that was just given a category leaves the list at once.
    sig = (
        tuple((c["slug"], c.get("archiveSize"), *((c.get("card") or {}).get(k) for k in ("Title", "Author", "Category", "Languages"))) for c in cards),
        tuple(sorted((k, tuple(v)) for k, v in collections.items())),
    )
    with _cache_lock:
        if _cache["data"] and _cache["sig"] == sig and time.time() - _cache["at"] < CACHE_TTL:
            return {**_cache["data"], "loudness": measured}
    data = compute_stats(cards, collections, n_collections)
    with _cache_lock:
        _cache.update(at=time.time(), sig=sig, data=data)
    return {**data, "loudness": measured}
