"""Ages: reading a card's age range and working out a child's age from a birthday. No database, no requests."""
from __future__ import annotations

import datetime as dt
import math
import re
from typing import Any

# What JavaScript counts as white space. `parse_age` has to read a range exactly as `parseAge` in the web app does
# (frontend/src/lib/cards.ts), and Python's own idea of white space is not quite the same.
_JS_SPACES = "\t\n\v\f\r \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff"
_S = f"[{_JS_SPACES}]"
_TRIM = re.compile(rf"^{_S}+|{_S}+\Z")
_PREFIX = re.compile(rf"^ages?{_S}+")
# re.ASCII: digits and word boundaries are ASCII only, as in JavaScript.
_YEARS = re.compile(rf"{_S}*(years?|yrs?)\b\.?({_S}+old\b)?", re.ASCII)
# Used with fullmatch: `$` in Python would also accept a newline at the end.
_RANGE = re.compile(rf"(\d+)(?:{_S}*(?:-|–|—|to){_S}*(\d+)|{_S}*(\+|and (?:up|over|older)))?", re.ASCII)
_BIRTHDAY = re.compile(r"(\d{4})-(\d{2})-(\d{2})", re.ASCII)


def parse_age(text: Any) -> tuple[float, float] | None:
    """(min, max) of an age range typed by an admin ("3-8", "Ages 4 to 7", "8+", "5"), max infinite when open ended;
    None when it cannot be understood."""
    cleaned = _TRIM.sub("", str(text or "")).lower()
    cleaned = _YEARS.sub("", _PREFIX.sub("", cleaned))
    found = _RANGE.fullmatch(cleaned)
    if not found:
        return None
    low, high, open_ended = found.groups()
    # float, like JavaScript's Number: a silly number of digits is just a very big age.
    youngest = float(low)
    oldest = math.inf if open_ended else float(high if high is not None else low)
    return (youngest, oldest) if youngest <= oldest else None


def today() -> dt.date:
    """The server's local date (tests replace this)."""
    return dt.date.today()


def parse_birthday(text: Any) -> dt.date | None:
    """The date in "YYYY-MM-DD", or None when it is not one."""
    found = _BIRTHDAY.fullmatch(text) if isinstance(text, str) else None
    if not found:
        return None
    try:
        return dt.date(*(int(part) for part in found.groups()))
    except ValueError:
        return None


def age_on(birthday: dt.date, on: dt.date) -> int:
    """Age in whole years. Someone born on 29 February has their birthday on 1 March in other years."""
    return on.year - birthday.year - ((on.month, on.day) < (birthday.month, birthday.day))


def fits(card: dict[str, Any], age: int) -> bool:
    """True when the card's age range includes `age`; False when the card has no readable age."""
    found = parse_age((card.get("card") or {}).get("AgeRange"))
    return found is not None and found[0] <= age <= found[1]
