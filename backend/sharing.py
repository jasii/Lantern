"""Which cards each household may see.

A household sees only cards shared with it: a whole collection (cards added to the collection
later follow automatically) or single cards. A household can also get every new card
automatically. `CardFilter` in parental.py applies this to every path that lists, plays or
describes a card; `visible_slugs` is the one place that works out the set.
"""
from __future__ import annotations

import sqlite3
import time
from typing import Any, Callable

from .collection_store import AUTO_PREFIX, auto_groups
from .db import get_setting, set_setting


def init_sharing(db: sqlite3.Connection) -> None:
    db.executescript(
        """
        CREATE TABLE IF NOT EXISTS household_collection_shares (
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            collection_key TEXT NOT NULL,
            shared_at REAL NOT NULL,
            PRIMARY KEY (household_id, collection_key)
        );
        CREATE TABLE IF NOT EXISTS household_card_shares (
            household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE,
            card_slug TEXT NOT NULL,
            shared_at REAL NOT NULL,
            PRIMARY KEY (household_id, card_slug)
        );
        """
    )
    if not any(c["name"] == "auto_new_cards" for c in db.execute("PRAGMA table_info(households)")):
        db.execute("ALTER TABLE households ADD COLUMN auto_new_cards INTEGER NOT NULL DEFAULT 0")


# ---------------------------------------------------------------------------
# What a household sees
# ---------------------------------------------------------------------------


def shared_collection_keys(db: sqlite3.Connection, household_id: str) -> list[str]:
    return [
        r["collection_key"]
        for r in db.execute(
            "SELECT collection_key FROM household_collection_shares WHERE household_id = ? ORDER BY collection_key",
            (household_id,),
        )
    ]


def shared_card_slugs(db: sqlite3.Connection, household_id: str) -> list[str]:
    return [
        r["card_slug"]
        for r in db.execute(
            "SELECT card_slug FROM household_card_shares WHERE household_id = ? ORDER BY card_slug", (household_id,)
        )
    ]


def needs_library(db: sqlite3.Connection, household_id: str) -> bool:
    """Automatic collections are worked out from titles, so sharing one needs the whole library."""
    return (
        db.execute(
            "SELECT 1 FROM household_collection_shares WHERE household_id = ? AND collection_key LIKE ? LIMIT 1",
            (household_id, AUTO_PREFIX + "%"),
        ).fetchone()
        is not None
    )


def visible_slugs(
    db: sqlite3.Connection, household_id: str, library: Callable[[], list[dict[str, Any]]] | None = None
) -> set[str]:
    """Slugs this household may see: single shares plus the members of every shared collection.

    `library` is only called when an automatic collection is shared.
    """
    slugs = set(shared_card_slugs(db, household_id))
    stored = []
    autos = set()
    for key in shared_collection_keys(db, household_id):
        if key.startswith(AUTO_PREFIX):
            autos.add(key[len(AUTO_PREFIX):])
        elif key.isdigit():
            stored.append(int(key))
    if stored:
        marks = ",".join("?" * len(stored))
        slugs.update(
            r["card_slug"]
            for r in db.execute(
                f"SELECT cc.card_slug FROM collection_cards cc JOIN collections c ON c.id = cc.collection_id "
                f"WHERE c.hidden = 0 AND c.id IN ({marks})",
                stored,
            )
        )
    if autos and library is not None:
        # A stored collection with the same name takes the automatic one's place (and its shares move with it).
        claimed = {
            n.casefold()
            for r in db.execute("SELECT name, auto_name FROM collections")
            for n in (r["name"], r["auto_name"])
            if n
        }
        for name, group in auto_groups(library()).items():
            if name in autos and name.casefold() not in claimed:
                slugs.update(group)
    return slugs


def household_cards(
    db: sqlite3.Connection, household_id: str | None, cards: list[dict[str, Any]]
) -> list[dict[str, Any]]:
    """`cards` limited to what the household sees; nothing when there is no household."""
    if not household_id:
        return []
    visible = visible_slugs(db, household_id, lambda: cards)
    return [c for c in cards if c["slug"] in visible]


def card_visible(db: sqlite3.Connection, household_id: str | None, slug: str, library: Callable[[], list[dict[str, Any]]] | None = None) -> bool:
    if not household_id:
        return False
    return slug in visible_slugs(db, household_id, library)


# ---------------------------------------------------------------------------
# Changing shares
# ---------------------------------------------------------------------------


def all_household_ids(db: sqlite3.Connection) -> list[str]:
    return [r["id"] for r in db.execute("SELECT id FROM households ORDER BY created_at, rowid")]


def share_cards(db: sqlite3.Connection, household_ids: list[str], slugs: list[str]) -> None:
    now = time.time()
    db.executemany(
        "INSERT OR IGNORE INTO household_card_shares (household_id, card_slug, shared_at) VALUES (?, ?, ?)",
        [(h, s, now) for h in household_ids for s in slugs],
    )


def share_every_card(db: sqlite3.Connection, household_id: str) -> None:
    """Share every card a library scan has recorded, without scanning again."""
    share_cards(db, [household_id], [r["card_slug"] for r in db.execute("SELECT card_slug FROM card_first_seen")])


def unshare_cards(db: sqlite3.Connection, household_ids: list[str], slugs: list[str]) -> None:
    db.executemany(
        "DELETE FROM household_card_shares WHERE household_id = ? AND card_slug = ?",
        [(h, s) for h in household_ids for s in slugs],
    )


def share_collections(db: sqlite3.Connection, household_ids: list[str], keys: list[str]) -> None:
    now = time.time()
    db.executemany(
        "INSERT OR IGNORE INTO household_collection_shares (household_id, collection_key, shared_at) VALUES (?, ?, ?)",
        [(h, k, now) for h in household_ids for k in keys],
    )


def unshare_collections(db: sqlite3.Connection, household_ids: list[str], keys: list[str]) -> None:
    db.executemany(
        "DELETE FROM household_collection_shares WHERE household_id = ? AND collection_key = ?",
        [(h, k) for h in household_ids for k in keys],
    )


def rekey_collection(db: sqlite3.Connection, old_key: str, new_key: str) -> None:
    """A collection's key changes when an automatic one is stored (or restored); its shares move with it."""
    db.execute(
        "UPDATE OR IGNORE household_collection_shares SET collection_key = ? WHERE collection_key = ?", (new_key, old_key)
    )
    db.execute("DELETE FROM household_collection_shares WHERE collection_key = ?", (old_key,))


def forget_collection(db: sqlite3.Connection, key: str) -> None:
    db.execute("DELETE FROM household_collection_shares WHERE collection_key = ?", (key,))


def auto_share(db: sqlite3.Connection, slugs: list[str]) -> None:
    """Share new cards with every household that gets new cards automatically."""
    if not slugs:
        return
    ids = [r["id"] for r in db.execute("SELECT id FROM households WHERE auto_new_cards = 1")]
    share_cards(db, ids, slugs)


def on_scan(db: sqlite3.Connection, cards: list[dict[str, Any]], new_slugs: list[str]) -> None:
    """Called after each library scan with the cards that appeared for the first time.

    The first scan after sharing was introduced grants every card to the households that exist
    then and turns on "new cards automatically" for them, so nothing they saw disappears.
    It runs once, whether or not there are households yet; households made later get every card
    when they are created (`create_household`).
    """
    if get_setting(db, "sharing_migrated", "0") != "1":
        share_cards(db, all_household_ids(db), [c["slug"] for c in cards])
        db.execute("UPDATE households SET auto_new_cards = 1")
        set_setting(db, "sharing_migrated", "1")
    auto_share(db, new_slugs)
    # Shares of cards missing from a scan are kept on purpose: a scan can skip an archive that
    # failed to index, and a card that comes back should keep its households. Unknown slugs grant nothing.
