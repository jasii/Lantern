"""Track icons: the library of every small icon in the uploaded cards, and the icons chosen for tracks.

Icons are plain PNG files named by the first 32 hex characters of their SHA-256, kept in the data folder
(`icons/`), so the same picture is stored once. The library is read from the uploaded cards' indexed `images/<N>.png`
files; it is rebuilt when the set of uploaded archives changes (checked on the first request after that).

`match` picks a library picture for each track title by the words they share; the bundled number icons never match.
"""
from __future__ import annotations

import hashlib
import io
import json
import math
import re
import sqlite3
import unicodedata
from collections import Counter
from functools import cache
from pathlib import Path
from typing import Any

from PIL import Image

from . import db as dbmod
from .artwork import UploadError, clean_upload

ICON_ID = re.compile(r"[0-9a-f]{32}")
LIBRARY_MAX_SIZE = 64  # only small icons are track icons; a bigger picture is a cover
TRACK_ICON_SIZE = (16, 16)
MAX_TITLES = 5
SIGNATURE_KEY = "icon_library_signature"


def init_icon_store(db: sqlite3.Connection) -> None:
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS icon_library (
            icon_id TEXT NOT NULL,
            card_slug TEXT NOT NULL,
            track_num INTEGER NOT NULL,
            title TEXT NOT NULL,
            PRIMARY KEY (card_slug, track_num)
        );
        CREATE INDEX IF NOT EXISTS idx_icon_library_icon ON icon_library(icon_id);
        """
    )


def icon_dir() -> Path:
    return dbmod.DATA_DIR / "icons"


# The number icons (1 to 100, drawn by scripts/make_number_icons.py) are the default track artwork of Audiobookshelf cards.
NUMBER_ICON_DIR = Path(__file__).resolve().parent / "number_icons"
NUMBER_ICON_MAX = 100


@cache
def _number_icons() -> tuple[dict[int, str], dict[str, Path]]:
    """(track number -> icon id, icon id -> file) for the bundled set, read and hashed once."""
    by_num: dict[int, str] = {}
    by_id: dict[str, Path] = {}
    for n in range(1, NUMBER_ICON_MAX + 1):
        path = NUMBER_ICON_DIR / f"{n}.png"
        if path.is_file():
            icon_id = hashlib.sha256(path.read_bytes()).hexdigest()[:32]
            by_num[n] = icon_id
            by_id[icon_id] = path
    return by_num, by_id


def number_icon_id(num: int) -> str | None:
    """The id of the number icon for a displayed track number, or None above 100."""
    return _number_icons()[0].get(num)


def number_icon_bytes(num: int) -> bytes | None:
    icon_id = number_icon_id(num)
    return _number_icons()[1][icon_id].read_bytes() if icon_id else None


def icon_path(icon_id: str) -> Path | None:
    """The file for an icon id (a stored icon, or one of the bundled number icons), or None when the id is malformed or unknown."""
    if not ICON_ID.fullmatch(icon_id or ""):
        return None
    path = icon_dir() / f"{icon_id}.png"
    return path if path.is_file() else _number_icons()[1].get(icon_id)


def icon_url(icon_id: str) -> str:
    return f"/api/icons/{icon_id}.png"


def store_png(data: bytes) -> str:
    """Saves PNG bytes under their hash and returns the id. Writing the same picture again changes nothing."""
    icon_id = hashlib.sha256(data).hexdigest()[:32]
    folder = icon_dir()
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / f"{icon_id}.png"
    if not path.is_file():
        tmp = path.with_suffix(".tmp")
        tmp.write_bytes(data)
        tmp.replace(path)
    return icon_id


def save_uploaded_icon(data: bytes) -> str:
    """An uploaded picture (PNG, JPEG or WebP) as a track icon: no metadata, scaled to 16x16 with hard edges when
    it is bigger, kept as it is when it is smaller. Raises UploadError."""
    img = Image.open(io.BytesIO(clean_upload(data))).convert("RGBA")
    if img.width > TRACK_ICON_SIZE[0] or img.height > TRACK_ICON_SIZE[1]:
        img = img.resize(TRACK_ICON_SIZE, Image.Resampling.NEAREST)
    out = io.BytesIO()
    img.save(out, "PNG")
    return store_png(out.getvalue())


# ---------------------------------------------------------------------------
# The library of icons from uploaded cards
# ---------------------------------------------------------------------------


def _icon_file(url: str) -> Path | None:
    from .archives import CACHE_DIR
    import urllib.parse

    if not url.startswith("/cache/"):
        return None
    root = CACHE_DIR.resolve()
    target = (CACHE_DIR / urllib.parse.unquote(url[len("/cache/"):])).resolve()
    return target if target.is_relative_to(root) and target.is_file() else None


def _small_png(path: Path) -> bytes | None:
    """The file as PNG bytes when it is a small picture (an icon), else None."""
    try:
        with Image.open(path) as img:
            if img.width > LIBRARY_MAX_SIZE or img.height > LIBRARY_MAX_SIZE:
                return None
            if img.format == "PNG":
                return path.read_bytes()
            out = io.BytesIO()
            img.convert("RGBA").save(out, "PNG")
            return out.getvalue()
    except Exception:  # a broken picture in an archive is just not an icon
        return None


def _signature(cards: list[dict[str, Any]]) -> str:
    parts = sorted((c["slug"], c.get("archiveName") or "", c.get("archiveSize") or 0) for c in cards)
    return hashlib.sha256(json.dumps(parts).encode()).hexdigest()


def uploaded_cards(cards: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [c for c in cards if c.get("source") != "audiobookshelf" and c.get("archiveName")]


def ensure_library(db: sqlite3.Connection, cards: list[dict[str, Any]]) -> None:
    """Rebuilds the icon index when the uploaded archives are not the ones it was built from."""
    mine = uploaded_cards(cards)
    sig = _signature(mine)
    row = db.execute("SELECT value FROM app_settings WHERE key = ?", (SIGNATURE_KEY,)).fetchone()
    if row and row["value"] == sig:
        return
    rows = []
    for card in mine:
        for t in card.get("tracks") or []:
            # The card's own picture, not an icon chosen over it.
            url = t.get("originalIconUrl") if t.get("iconChosen") else t.get("iconUrl")
            path = _icon_file(url) if url else None
            data = _small_png(path) if path else None
            if data is None:
                continue
            rows.append((store_png(data), card["slug"], int(t.get("num") or 0), (t.get("title") or "").strip()))
    db.execute("DELETE FROM icon_library")
    db.executemany("INSERT OR REPLACE INTO icon_library (icon_id, card_slug, track_num, title) VALUES (?, ?, ?, ?)", rows)
    db.execute("INSERT OR REPLACE INTO app_settings (key, value) VALUES (?, ?)", (SIGNATURE_KEY, sig))
    db.commit()
    _indexes.clear()


def search(
    db: sqlite3.Connection, q: str, page: int, page_size: int, slugs: set[str] | None = None, numbers: bool = True
) -> dict[str, Any]:
    """{items: [{id, url, titles, count}], total}: one entry per distinct icon, most used first, filtered by the
    track titles it came from. `slugs` limits it to those cards (None: all); numbers=False leaves the number icons out."""
    by_icon: dict[str, list[str]] = {}
    for r in db.execute("SELECT icon_id, card_slug, title FROM icon_library ORDER BY card_slug, track_num"):
        if (slugs is None or r["card_slug"] in slugs) and (numbers or r["icon_id"] not in _number_icons()[1]):
            by_icon.setdefault(r["icon_id"], []).append(r["title"])
    needle = " ".join((q or "").split()).casefold()
    items = []
    for icon_id, titles in by_icon.items():
        if needle and not any(needle in t.casefold() for t in titles):
            continue
        shown = list(dict.fromkeys(t for t in titles if t))[:MAX_TITLES]
        items.append({"id": icon_id, "url": icon_url(icon_id), "titles": shown, "count": len(titles)})
    items.sort(key=lambda i: (-i["count"], (i["titles"][0].casefold() if i["titles"] else ""), i["id"]))
    start = (page - 1) * page_size
    return {"items": items[start : start + page_size], "total": len(items)}


# ---------------------------------------------------------------------------
# Pictures from track names
# ---------------------------------------------------------------------------

# Words that do not say what a title is about, in English, Spanish, French and German (accents already folded).
_STOP_WORDS = frozenset(
    """the and of a an chapter part track episode story stories intro introduction outro credits bonus song book kids
    children child for with from that this these those his her its our your their you are was were has have had not
    but all any who why how what when where into onto out off over under about after before again then than them they
    she him one two three four five six seven eight nine ten first second third next end side disc audio read reading
    tale tales volume quiz question answer icon contents foreword afterword prologue epilogue glossary page day music
    sting short long
    capitulo cap parte pista cuento cuentos historia historias introduccion creditos pregunta respuesta pagina dia
    musica prologo epilogo glosario indice fin del las los una uno por con para que
    chapitre partie piste histoire histoires generique jour musique preface les des une aux pour avec qui fin
    kapitel teil seite geschichte geschichten einleitung frage antwort tag musik vorwort nachwort inhalt ende der die
    das und ein eine einer mit von zum zur""".split()
)
# Words that say little about a picture: they add to a match but never make one.
_WEAK_WORDS = frozenset("great last new big little time way good world mrs".split())
# A word found in more than this many titles (or this share of them, in a big library) says too little on its own.
_COMMON_TITLES = 5
_COMMON_SHARE = 0.02
# The least share of an icon's titles that must have a shared word: below it the picture is used for unrelated names.
_MIN_SHARE = 0.25
_INDEXES_KEPT = 8
_indexes: dict[tuple[str, frozenset[str] | None], "_Index"] = {}


def _tokens(title: str) -> list[str]:
    """Casefolded, accent-free runs of letters and digits."""
    flat = "".join(c for c in unicodedata.normalize("NFKD", title.casefold()) if not unicodedata.combining(c))
    return re.findall(r"[^\W_]+", flat.replace("'", "").replace("\u2019", ""))


def _singular(word: str) -> str:
    if len(word) > 4 and word.endswith("ies"):
        return word[:-3] + "y"
    if len(word) > 4 and word.endswith(("xes", "ches", "shes", "sses", "zzes")):
        return word[:-2]
    if len(word) > 3 and word.endswith("s") and not word.endswith(("ss", "us", "is")):
        return word[:-1]
    return word


def _words(title: str) -> frozenset[str]:
    """The words of a title that can say what it is about."""
    out = set()
    for token in _tokens(title):
        for word in re.findall(r"[^\W\d_]+", token):
            single = _singular(word)
            if len(single) >= 3 and word not in _STOP_WORDS and single not in _STOP_WORDS:
                out.add(single)
    return frozenset(out)


class _Index:
    def __init__(self, rows: list[tuple[str, str]]) -> None:
        """`rows` are (icon id, track title)."""
        numbers = _number_icons()[1]
        titles: dict[str, dict[str, None]] = {}  # icon -> its distinct titles
        self.uses: Counter[str] = Counter()
        self.exact: dict[str, Counter[str]] = {}  # whole title -> icon -> times
        for icon_id, title in rows:
            if icon_id in numbers:
                continue
            key = " ".join(_tokens(title))
            if not key:
                continue
            self.uses[icon_id] += 1
            titles.setdefault(icon_id, {})[key] = None
            self.exact.setdefault(key, Counter())[icon_id] += 1
        words = {key: _words(key) for key in self.exact}
        self.total = len(words)
        self.df: Counter[str] = Counter(w for found in words.values() for w in found)
        # Titles that say nothing ("Chapter 9") are left out; an icon with no others never matches.
        self.titles = {icon_id: found for icon_id, keys in titles.items() if (found := {words[key] for key in keys} - {frozenset()})}
        self.postings: dict[str, set[str]] = {}
        for icon_id, sets in self.titles.items():
            for found in sets:
                for word in found:
                    self.postings.setdefault(word, set()).add(icon_id)

    def ranked(self, title: str) -> list[str]:
        """The icons that fit this title well enough, best first."""
        key = " ".join(_tokens(title))
        wanted = _words(title)
        if not wanted:  # "Chapter 1" says nothing, even when another card has that very title
            return []
        exact = self.exact.get(key, Counter())
        out = sorted(exact, key=lambda i: (-exact[i], i))
        common = max(_COMMON_TITLES, self.total * _COMMON_SHARE)
        candidates: set[str] = set()
        for word in wanted - _WEAK_WORDS:
            if self.df.get(word, common + 1) <= common:
                candidates |= self.postings.get(word, set())
        scored = []
        for icon_id in candidates.difference(exact):
            sets = self.titles[icon_id]
            hits = [found for found in sets if found & wanted]
            shared = set().union(*(wanted & found for found in hits))
            share = len(hits) / len(sets)
            # How much of a title the shared words are: one word out of seven says little about the picture.
            covers = max(len(wanted & found) / len(found) for found in hits)
            if share < _MIN_SHARE or (len(hits) == 1 and len(shared) == 1 and covers < 0.5):
                continue
            rarity = sum(math.log((self.total + 1) / self.df[w]) for w in shared)
            agreement = min(len(hits), 4)  # several titles with the word is strong evidence
            scored.append((-rarity * share * covers * agreement, -self.uses[icon_id], icon_id))
        return out + [icon_id for _score, _uses, icon_id in sorted(scored)]


def _index(db: sqlite3.Connection, slugs: set[str] | None) -> _Index:
    """The word index of the library (of those cards only), kept until the library is rebuilt."""
    row = db.execute("SELECT value FROM app_settings WHERE key = ?", (SIGNATURE_KEY,)).fetchone()
    key = (row["value"] if row else "", None if slugs is None else frozenset(slugs))
    found = _indexes.get(key)
    if found is None:
        rows = db.execute("SELECT icon_id, card_slug, title FROM icon_library ORDER BY card_slug, track_num")
        found = _Index([(r["icon_id"], r["title"]) for r in rows if slugs is None or r["card_slug"] in slugs])
        while len(_indexes) >= _INDEXES_KEPT:
            _indexes.pop(next(iter(_indexes)), None)
        _indexes[key] = found
    return found


def match(
    db: sqlite3.Connection, titles: list[str], slugs: set[str] | None = None, used: set[str] | None = None
) -> list[str | None]:
    """An icon id or None for each title, in order. A picture is not repeated (nor one in `used` taken) while another
    good match exists."""
    index = _index(db, slugs)
    ranked = [index.ranked(title) for title in titles]
    taken = set(used or ())
    out: list[str | None] = [None] * len(titles)
    # Titles that some card has word for word choose first.
    for i in sorted(range(len(titles)), key=lambda i: (" ".join(_tokens(titles[i])) not in index.exact, i)):
        if ranked[i]:
            out[i] = next((icon for icon in ranked[i] if icon not in taken), ranked[i][0])
            taken.add(out[i])
    return out
