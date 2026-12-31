"""Group cards into collections by what their titles share."""

from __future__ import annotations

import re
from collections import Counter
from typing import Any

MIN_CARDS = 2

# Series whose titles have no separator to split on.
PATTERNS = [
    ("5-Minute Stories", re.compile(r"\b5[- ]min(ute)?s?\b|\ben 5 minutos\b", re.I)),
    ("The Dinosaur That Pooped", re.compile(r"^the dinosaur that pooped\b", re.I)),
    ("Brambly Hedge", re.compile(r"\bbrambly hedge\b", re.I)),
    ("Wondergarten", re.compile(r"\bwondergarten\b", re.I)),
    ("Coloreando", re.compile(r"^coloreando\b", re.I)),
]

# Brackets that describe the edition, not a series.
EDITION = re.compile(r"\s*\((digital|audio|audiobook|unabridged|abridged)\)\s*$", re.I)
# "Marvel: ...", "Camp Owl Mysteries - ...", "Totally Random... ..."
PREFIX = re.compile(r"^(.+?)(?::\s+|\s+[-–—]\s+|(?:\.{3}|…)\s*)(?=\S)")
# "Tiger (Young Zoologist)", "Prince Caspian (Chronicles of Narnia Book 4)"
SUFFIX = re.compile(r"\(([^()]+)\)\s*$")
VOLUME = re.compile(r"[\s,]*(?:#|\b(?:book|vol\.?|volume|part)\s*)\d+\s*$", re.I)
# "The Golden Compass: His Dark Materials, Book 1": the series comes after the book's own title.
SERIES = re.compile(r"(?::\s+|\s+[-–—]\s+)([^:]+?)[\s,]*(?:#|\b(?:book|vol\.?|volume|part)\s*)\d+\s*$", re.I)


def _names(title: str) -> list[str]:
    names = [name for name, pattern in PATTERNS if pattern.search(title)]
    for rule in (SUFFIX, SERIES, PREFIX):
        m = rule.search(title)
        name = VOLUME.sub("", m.group(1)).strip() if m else ""
        # "Coloreando: ..." is already covered by its pattern.
        if name and name.casefold() not in {n.casefold() for n in names}:
            names.append(name)
    return names


def collections_by_slug(cards: list[dict[str, Any]]) -> dict[str, list[str]]:
    """Map each card slug to the names of the collections it belongs to."""
    titles = {c["slug"]: EDITION.sub("", (c.get("card") or {}).get("Title") or "").strip() for c in cards}
    found = {slug: _names(title) for slug, title in titles.items()}

    spellings: dict[str, Counter[str]] = {}
    for names in found.values():
        for name in names:
            spellings.setdefault(name.casefold(), Counter())[name] += 1
    # A card called just "Dinosaurs" belongs with "Dinosaurs: Triceratops".
    for slug, title in titles.items():
        key = title.casefold()
        if key in spellings and key not in {n.casefold() for n in found[slug]}:
            found[slug].append(title)
            spellings[key][title] += 1

    label = {k: c.most_common(1)[0][0] for k, c in spellings.items() if sum(c.values()) >= MIN_CARDS}
    return {slug: [label[n.casefold()] for n in names if n.casefold() in label] for slug, names in found.items()}
