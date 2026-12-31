"""NFC card links: a family's own choice of which book a physical card plays.

A parent links a card the library does not know to a book, and every phone in the same family then plays that book
for the card. The card is never written to. Only the card's ID is stored (never the rest of its web address), plus,
when a parent's phone found or was given it, the name of the original card ("Moana") so the family can tell which
card a link is for. A link belongs to one family: another family's links are never read, written or shown.

Everything pure (the ID check, the precedence rules) is at the top; the database helpers follow.
"""
from __future__ import annotations

import re
import sqlite3
import time
import unicodedata
from typing import Any

MAX_LINKS = 200

# The original card's name is kept to this many characters; a longer one sent by an app is cut.
MAX_ORIGINAL_TITLE = 120

# A request with a longer raw name is refused outright.
MAX_RAW_ORIGINAL_TITLE = 500

# How a linked card plays: carry on where the book left off, or from its first track.
START_MODES = ("resume", "beginning")

# The IDs the app reads off a tag: an original card's 5 characters, or a Lantern tag's up to 64 (which may also hold ".").
_CARD_ID = re.compile(r"^[A-Za-z0-9_.\-]{1,64}$")


def clean_card_id(value: Any) -> str | None:
    """The card ID when it is one the app can read off a tag (case-sensitive), else None."""
    return value if isinstance(value, str) and _CARD_ID.fullmatch(value) else None


def clean_original_title(value: Any) -> str | None:
    """An original card's name made safe to store and show: control and format characters (and line or paragraph
    separators) become spaces, runs of whitespace collapse, the ends are trimmed and it is cut to 120 characters.
    Anything that is not text, or is blank once cleaned, gives None."""
    if not isinstance(value, str):
        return None
    spaced = "".join(" " if unicodedata.category(ch) in ("Cc", "Cf", "Zl", "Zp") else ch for ch in value)
    return " ".join(spaced.split())[:MAX_ORIGINAL_TITLE].strip() or None


def own_book_slug(cards: list[dict[str, Any]], card_id: str) -> str | None:
    """The slug of the book this card is its own in the given cards: its card ID matches, else (a Lantern tag) its slug."""
    for c in cards:
        if ((c.get("card") or {}).get("CardID") or "").strip() == card_id:
            return c["slug"]
    return next((c["slug"] for c in cards if c["slug"] == card_id), None)


def effective_for_child(
    links: list[dict[str, Any]], family_cards: list[dict[str, Any]], allows, allow_relink: bool
) -> tuple[list[dict[str, Any]], list[str]]:
    """What a child is told: ([{cardId, slug, start, loop}] the child may open, [cardId] linked but not for this child).

    The own-book check is made against the whole family library, not the child's shelf, so a leftover link never takes
    over a card whose own book the family has. With the switch off such a link is left out; with it on the link wins.
    The second list holds bare IDs only: the child already holds those cards and learns nothing about the book.
    """
    by_slug = {c["slug"]: c for c in family_cards}
    ok: list[dict[str, Any]] = []
    blocked: list[str] = []
    for link in links:
        if not allow_relink and own_book_slug(family_cards, link["cardId"]):
            continue
        card = by_slug.get(link["slug"])
        if card is not None and allows(card):
            ok.append({"cardId": link["cardId"], "slug": link["slug"], "start": link["start"], "loop": link["loop"]})
        else:
            blocked.append(link["cardId"])
    return ok, blocked


# ---------------------------------------------------------------------------
# Database
# ---------------------------------------------------------------------------


def init_nfc_links(db: sqlite3.Connection) -> None:
    if not any(c["name"] == "nfc_allow_relink" for c in db.execute("PRAGMA table_info(households)")):
        # Parents may only link cards the family library does not know, until a family turns this on.
        db.execute("ALTER TABLE households ADD COLUMN nfc_allow_relink INTEGER NOT NULL DEFAULT 0")
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS nfc_card_links (
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            card_id TEXT NOT NULL,
            slug TEXT NOT NULL,
            linked_by TEXT NOT NULL,
            linked_at REAL NOT NULL,
            start_mode TEXT NOT NULL DEFAULT 'resume',
            loop INTEGER NOT NULL DEFAULT 0,
            original_title TEXT,
            PRIMARY KEY (household_id, card_id)
        );
        """
    )
    # The table is live on servers that created it without the play options.
    have = {c["name"] for c in db.execute("PRAGMA table_info(nfc_card_links)")}
    if "start_mode" not in have:
        db.execute("ALTER TABLE nfc_card_links ADD COLUMN start_mode TEXT NOT NULL DEFAULT 'resume'")
    if "loop" not in have:
        db.execute("ALTER TABLE nfc_card_links ADD COLUMN loop INTEGER NOT NULL DEFAULT 0")
    if "original_title" not in have:
        db.execute("ALTER TABLE nfc_card_links ADD COLUMN original_title TEXT")


def get_allow_relink(db: sqlite3.Connection, household_id: str) -> bool:
    row = db.execute("SELECT nfc_allow_relink FROM households WHERE id = ?", (household_id,)).fetchone()
    return bool(row and row["nfc_allow_relink"])


def set_allow_relink(db: sqlite3.Connection, household_id: str, allow: bool) -> None:
    db.execute("UPDATE households SET nfc_allow_relink = ? WHERE id = ?", (1 if allow else 0, household_id))


def list_links(db: sqlite3.Connection, household_id: str) -> list[dict[str, Any]]:
    rows = db.execute(
        "SELECT card_id, slug, linked_at, start_mode, loop, original_title FROM nfc_card_links "
        "WHERE household_id = ? ORDER BY linked_at, card_id",
        (household_id,),
    ).fetchall()
    return [
        {
            "cardId": r["card_id"], "slug": r["slug"], "linkedAt": r["linked_at"], "start": r["start_mode"],
            "loop": bool(r["loop"]), "originalTitle": r["original_title"],
        }
        for r in rows
    ]


def count_links(db: sqlite3.Connection, household_id: str) -> int:
    return db.execute("SELECT COUNT(*) AS n FROM nfc_card_links WHERE household_id = ?", (household_id,)).fetchone()["n"]


def has_link(db: sqlite3.Connection, household_id: str, card_id: str) -> bool:
    return bool(db.execute("SELECT 1 FROM nfc_card_links WHERE household_id = ? AND card_id = ?", (household_id, card_id)).fetchone())


def link_options(db: sqlite3.Connection, household_id: str, card_id: str) -> tuple[str, bool] | None:
    """(start, loop) of an existing link, or None when the card has no link."""
    row = db.execute(
        "SELECT start_mode, loop FROM nfc_card_links WHERE household_id = ? AND card_id = ?", (household_id, card_id)
    ).fetchone()
    return (row["start_mode"], bool(row["loop"])) if row else None


def save_link(
    db: sqlite3.Connection, household_id: str, card_id: str, slug: str, user_id: str, start: str = "resume", loop: bool = False,
    title: str | None = None,
) -> None:
    """Add or replace a link. INSERT OR REPLACE would drop the original card's name already stored, so it is carried
    over unless [title] (already cleaned) is given."""
    db.execute(
        "INSERT OR REPLACE INTO nfc_card_links (household_id, card_id, slug, linked_by, linked_at, start_mode, loop, original_title) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, COALESCE(?, (SELECT original_title FROM nfc_card_links WHERE household_id = ? AND card_id = ?)))",
        (household_id, card_id, slug, user_id, time.time(), start, 1 if loop else 0, title, household_id, card_id),
    )


def clear_original_title(db: sqlite3.Connection, household_id: str, card_id: str) -> None:
    db.execute("UPDATE nfc_card_links SET original_title = NULL WHERE household_id = ? AND card_id = ?", (household_id, card_id))


def fill_original_title(db: sqlite3.Connection, household_id: str, card_id: str, title: str) -> bool:
    """Store the name only when the link has none yet, in one statement, so a name a parent typed is never replaced
    by an automatic lookup. True when it was stored."""
    return bool(
        db.execute(
            "UPDATE nfc_card_links SET original_title = ? WHERE household_id = ? AND card_id = ? AND original_title IS NULL",
            (title, household_id, card_id),
        ).rowcount
    )


def remove_link(db: sqlite3.Connection, household_id: str, card_id: str) -> bool:
    return bool(db.execute("DELETE FROM nfc_card_links WHERE household_id = ? AND card_id = ?", (household_id, card_id)).rowcount)
