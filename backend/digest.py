"""Weekly listening digest per kid. Pure aggregation over play dicts, no database access."""
from __future__ import annotations

from collections import defaultdict
from datetime import date, datetime, timedelta
from typing import Any

FAVOURITE_PLAYS = 3
TOP_CARDS = 3


def week_start(today: date) -> float:
    """Local midnight six days before `today`, so the week is the last 7 days including today."""
    day = today - timedelta(days=6)
    return datetime(day.year, day.month, day.day).timestamp()


def usual_hour(plays: list[dict[str, Any]]) -> int | None:
    """Local hour of day (0-23) with the most listening time. Ties go to the earlier hour."""
    by_hour: dict[int, float] = defaultdict(float)
    for p in plays:
        by_hour[datetime.fromtimestamp(p["startedAt"]).hour] += max(p["listenSec"], 0.0) or 0.001
    if not by_hour:
        return None
    return min(by_hour, key=lambda h: (-by_hour[h], h))


def _card(slug: str, group: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "key": slug,
        "title": group[-1]["title"],
        "coverUrl": group[-1]["coverUrl"],
        "inLibrary": group[-1]["inLibrary"],
        "plays": len(group),
        "listenSec": sum(p["listenSec"] for p in group),
    }


def kid_digest(plays: list[dict[str, Any]], since: float) -> dict[str, Any]:
    """One kid's digest. `plays` are all of that kid's plays, oldest first; `since` starts the week."""
    week = [p for p in plays if p["startedAt"] >= since]
    before = {p["slug"] for p in plays if p["startedAt"] < since}

    groups: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for p in week:
        groups[p["slug"]].append(p)
    cards = [_card(slug, g) for slug, g in groups.items()]

    top = sorted(cards, key=lambda c: (-c["listenSec"], -c["plays"], c["title"]))[:TOP_CARDS]
    favourites = sorted(
        (c for c in cards if c["plays"] >= FAVOURITE_PLAYS and c["key"] not in before),
        key=lambda c: (-c["plays"], -c["listenSec"], c["title"]),
    )
    return {
        "empty": not week,
        "plays": len(week),
        "listenSec": sum(p["listenSec"] for p in week),
        "topCards": top,
        "newFavourites": favourites,
        "usualHour": usual_hour(week),
    }


def weekly_digest(
    kids: list[dict[str, Any]], plays: list[dict[str, Any]], today: date
) -> list[dict[str, Any]]:
    """A digest for each kid, including kids with no plays. Whatever is on the kid (`id`, `username`, picture) is kept."""
    since = week_start(today)
    by_user: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for p in plays:
        by_user[p["userId"]].append(p)
    return [
        {**k, **kid_digest(by_user.get(k["id"], []), since)}
        for k in kids
    ]
