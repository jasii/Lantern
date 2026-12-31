"""Indexed cards kept in memory, and the direct lookup of one card.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_card_index.py
"""
import json
import os
import shutil
import threading

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest

from backend import archives, card_overrides
from backend.db import get_db
from backend.tests.test_abs_cards import env, make  # noqa: F401  (env is a fixture)

NAME = "Story.7z"


def add_archive(name=NAME, title="Story", card_id="c1"):
    """An archive already indexed: a stand-in file and the stamp the indexer would have left."""
    path = archives.ARCHIVES_DIR / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(b"x")
    stat = path.stat()
    slug = archives.slug_for_archive(name)
    stamp = archives.CACHE_DIR / slug / ".stamp.json"
    stamp.parent.mkdir(parents=True, exist_ok=True)
    data = {
        "slug": slug,
        "archiveName": name,
        "archiveSize": 1,
        "downloadUrl": "",
        "coverUrl": None,
        "cacheRoot": slug,
        "card": {"Title": title, "CardID": card_id},
        "tracks": [{"num": 1, "title": "One", "duration": 5.0}],
        "manifest": {"files": {}},
        "raw": {"card": title},
    }
    stamp.write_text(json.dumps({"version": archives.INDEX_VERSION, "mtime_ns": stat.st_mtime_ns, "size": stat.st_size, "card_data": data}))
    return path, stamp, slug


@pytest.fixture()
def card(env, monkeypatch):
    # The stand-in archives cannot be unpacked, so a rebuild reports what it would have found.
    monkeypatch.setattr(archives, "list_7z_members", lambda path: [])
    path, stamp, slug = add_archive()
    archives.build_library()
    return path, stamp, slug


def title(slug):
    return archives.get_card_by_slug(slug)["card"]["Title"]


def no_stamp_reads(monkeypatch):
    real = archives.Path.read_text

    def read(self, *args, **kwargs):
        assert self.name != ".stamp.json", "stamp read again"
        return real(self, *args, **kwargs)

    monkeypatch.setattr(archives.Path, "read_text", read)


def test_memory_hit_does_not_read_stamps(card, monkeypatch):
    no_stamp_reads(monkeypatch)
    assert [c["card"]["Title"] for c in archives.build_library()] == ["Story"]
    assert title(card[2]) == "Story"


def test_direct_lookup_equals_the_library_entry(card, monkeypatch):
    slug = card[2]
    with get_db() as db:
        card_overrides.set_overrides(db, slug, {"author": "Me"})
    entry = next(c for c in archives.build_library() if c["slug"] == slug)
    monkeypatch.setattr(archives, "build_library", lambda: pytest.fail("scanned"))
    assert archives.get_card_by_slug(slug) == entry and entry["card"]["Author"] == "Me"


def test_edits_show_on_the_next_lookup(card):
    slug = card[2]
    with get_db() as db:
        card_overrides.set_overrides(db, slug, {"title": "Renamed"})
        card_overrides.set_track_titles(db, slug, {1: "First"})
    assert title(slug) == "Renamed" and archives.get_card_by_slug(slug)["trackTitles"] == {1: "First"}
    with get_db() as db:
        card_overrides.set_overrides(db, slug, {"title": ""})
    assert title(slug) == "Story"


def test_changes_to_a_returned_card_do_not_leak(card):
    for got in (archives.get_card_by_slug(card[2]), archives.build_library()[0]):
        got["slug"] = "other"
        got["card"]["Title"] = "Changed"
        got["tracks"][0]["title"] = "Changed"
        got["tracks"].clear()
    fresh = archives.get_card_by_slug(card[2])
    assert fresh["card"]["Title"] == "Story" and [t["title"] for t in fresh["tracks"]] == ["One"]


def test_changed_stamp_is_read_again(card):
    path, stamp, slug = card
    data = json.loads(stamp.read_text())
    data["card_data"]["card"]["Title"] = "Story, restamped"
    stamp.write_text(json.dumps(data))
    assert title(slug) == "Story, restamped"


@pytest.mark.parametrize("gone", ["stamp", "folder"])
def test_removed_stamp_or_cache_folder_rebuilds(card, gone):
    path, stamp, slug = card
    if gone == "stamp":
        stamp.unlink()
    else:
        shutil.rmtree(stamp.parent)
    assert title(slug) == "Story" and archives.get_card_by_slug(slug)["tracks"] == []  # rebuilt from the archive
    assert stamp.is_file()


def test_replaced_and_deleted_archive(card):
    path, stamp, slug = card
    path.write_bytes(b"other bytes")
    assert archives.get_card_by_slug(slug)["archiveSize"] == len(b"other bytes")
    path.unlink()
    assert archives.get_card_by_slug(slug) is None
    assert not any(key[1] == slug for key in archives._CARDS)
    assert archives.get_card_by_slug("unknown") is None


def test_lookup_does_not_wait_for_a_scan(card):
    got = []
    with archives.INDEX_LOCK:
        worker = threading.Thread(target=lambda: got.append(title(card[2])), daemon=True)
        worker.start()
        worker.join(5)
        assert got == ["Story"]


def test_direct_lookup_of_an_audiobookshelf_card(env, monkeypatch):
    slug = make(env)["slug"]
    assert archives.get_card_by_slug(slug)["slug"] == slug  # first lookup scans and records it
    entry = next(c for c in archives.build_library() if c["slug"] == slug)
    with monkeypatch.context() as m:
        m.setattr(archives, "build_library", lambda: pytest.fail("scanned"))
        assert archives.get_card_by_slug(slug) == entry
        with get_db() as db:
            db.execute("UPDATE abs_cards SET title = 'Renamed' WHERE slug = ?", (slug,))
        assert title(slug) == "Renamed"
    with get_db() as db:
        db.execute("DELETE FROM abs_cards WHERE slug = ?", (slug,))
    assert archives.get_card_by_slug(slug) is None


def test_remembered_library_does_not_scan(env, card, monkeypatch):
    path, _, slug = card
    abs_slug = make(env)["slug"]
    with monkeypatch.context() as m:
        m.setattr(archives, "build_library", lambda: pytest.fail("scanned"))
        # Cards from Audiobookshelf and edits come from the database, so they are never behind.
        assert {c["slug"] for c in archives.remembered_library()} == {slug, abs_slug}
        with get_db() as db:
            card_overrides.set_overrides(db, slug, {"title": "Edited"})
        assert next(c for c in archives.remembered_library() if c["slug"] == slug)["card"]["Title"] == "Edited"
        # An archive that left the disk is noticed by the next scan.
        path.unlink()
        assert slug in {c["slug"] for c in archives.remembered_library()}
    archives.build_library()
    assert slug not in {c["slug"] for c in archives.remembered_library()}


def test_remembered_library_scans_a_folder_it_has_not_seen(card, monkeypatch, tmp_path):
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "other")
    monkeypatch.setattr(archives, "build_library", lambda: ["scanned"])
    assert archives.remembered_library() == ["scanned"]
