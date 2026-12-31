"""Rearranging the tracks of a finished card: cards made in Lantern and Audiobookshelf books.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_track_order.py
"""
import asyncio
import json
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest

from backend import abs_cards, archives, card_refresh, icon_store, routes_card_details, routes_streams
from backend.chapters import chapter_marks, chapterize, finished_at, from_stored, to_stored
from backend.db import get_db
from backend.parental import _in_progress
from backend.tests import test_abs_cards
from backend.tests.test_abs_cards import A, ROOT, env, make  # noqa: F401 (env is a fixture)
from backend.tests.test_cards_create import needs_ffmpeg
from backend.tests.test_podcasts import made_card, pod, refresh, client  # noqa: F401 (fixtures)


def put(c, slug, order, changed_at=None, headers=None):
    return c.put(f"/api/admin/cards/{slug}/tracks/order", json={"order": order, "changedAt": changed_at},
                 headers=headers or ROOT())


def files_of(slug):
    card = archives.get_card_by_slug(slug)
    return [archives.ensure_audio_extracted(slug, t["num"], prefetch=False)[2].read_bytes() for t in card["tracks"]]


def images_of(slug, work):
    card = archives.get_card_by_slug(slug)
    root = card_refresh._unpack(archives.ARCHIVES_DIR / card["archiveName"], work)
    return {p.stem: p.read_bytes() for p in (root / "images").glob("[0-9]*.png")}


def save_marks(slug, first):
    with get_db() as db:
        db.execute("INSERT OR REPLACE INTO card_overrides (slug, track_titles, track_icons, updated_at) VALUES (?, ?, ?, 0)",
                   (slug, json.dumps({"1": "Renamed one"}), json.dumps({"3": "c" * 32})))
        db.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                   "VALUES ('root', ?, 3, 1.5, 5, 0, 5)", (slug,))
        db.execute("INSERT INTO abs_bookmarks (user_id, card_slug, time, title, created_at) VALUES ('root', ?, ?, 'in two', 0)",
                   (slug, first + 0.5))


def saved(slug):
    with get_db() as db:
        progress = db.execute("SELECT track_num, position_sec, updated_at FROM playback_progress WHERE card_slug = ?", (slug,)).fetchone()
        marks = [r["time"] for r in db.execute("SELECT time FROM abs_bookmarks WHERE card_slug = ?", (slug,))]
        row = db.execute("SELECT track_titles, track_icons FROM card_overrides WHERE slug = ?", (slug,)).fetchone()
    return tuple(progress), marks, json.loads(row["track_titles"]), json.loads(row["track_icons"])


@pytest.fixture()
def lnt(pod):
    pod.app.include_router(routes_card_details.router)
    pod.feed = [3, 2, 1]
    return pod


@needs_ffmpeg
def test_archive_reorder_moves_audio_titles_icons_and_places(lnt, tmp_path):
    slug = made_card(lnt, [1, 2, 3])
    before = archives.get_card_by_slug(slug)
    assert before["card"]["CardID"].startswith("lnt")
    audio = files_of(slug)
    lengths = [t["duration"] for t in before["tracks"]]
    save_marks(slug, lengths[0])

    r = put(lnt, slug, [3, 1, 2])
    assert r.status_code == 200, r.text
    card = r.json()["card"]
    assert [(t["num"], t["title"]) for t in card["tracks"]] == [(1, "Episode 3"), (2, "Renamed one"), (3, "Episode 2")]
    assert files_of(slug) == [audio[2], audio[0], audio[1]]
    progress, marks, titles, icons = saved(slug)
    assert progress == (1, 1.5, pytest.approx(5.001))
    assert marks == [pytest.approx(lengths[2] + lengths[0] + 0.5, abs=0.002)]
    assert titles == {"2": "Renamed one"} and icons == {"1": "c" * 32}
    changed = card["card"]["TracksChangedAt"]
    version = int(float(changed) * 1000)
    assert [t["audioUrl"] for t in card["tracks"]] == [f"/api/audio/{slug}/{n}/{version}" for n in (1, 2, 3)]
    assert lnt.get(f"/api/audio/{slug}/1/{version}", headers=ROOT()).content == audio[2]
    assert lnt.get(f"/api/audio/{slug}/1", headers=ROOT()).content == audio[2]
    stale = lnt.get(f"/api/audio/{slug}/1/{version - 1}", headers=ROOT())
    assert (stale.status_code, stale.json()["detail"]) == (404, "This card has changed")
    images = images_of(slug, tmp_path / "a")
    assert images == {str(n): icon_store.number_icon_bytes(n) for n in (1, 2, 3)}
    with get_db() as db:
        state = json.loads(card_refresh.get_row(db, slug)["episodes_json"])
    assert state["manualOrder"] is True and len(state["episodes"]) == 3
    assert not list(archives.ARCHIVES_DIR.glob(".*")) and not list(lnt.tmp.glob("podcast-refresh-*"))

    # The app's picture of the card is out of date; the same order changes nothing.
    assert put(lnt, slug, [2, 1, 3]).status_code == 409
    assert put(lnt, slug, [1, 2, 3], changed).status_code == 200
    assert archives.get_card_by_slug(slug)["card"]["TracksChangedAt"] == changed
    assert put(lnt, slug, [1, 1, 2], changed).status_code == 422
    assert put(lnt, slug, [1, 2], changed).status_code == 422


@needs_ffmpeg
def test_archive_chosen_icons_move_and_identical_audio_stays_apart(lnt, tmp_path):
    lnt.feed = [3, 2, 1]
    from backend.tests.test_podcasts import draft, make as make_card, result_of, start_import

    made = result_of(lnt, start_import(lnt, [1, 2, 3]))
    view = draft(lnt, made["draftId"])
    tracks = [{"id": t["id"], "title": t["title"]} for t in view["tracks"]]
    tracks[0]["iconNum"] = 7
    slug = result_of(lnt, make_card(lnt, view, tracks=tracks))["slug"]
    card = archives.get_card_by_slug(slug)
    root = card_refresh._unpack(archives.ARCHIVES_DIR / card["archiveName"], tmp_path / "x")
    # Give two tracks the very same audio.
    audio = sorted((root / "audio_files").iterdir())
    audio[1].write_bytes(audio[0].read_bytes())
    from backend import cards_create

    packed = tmp_path / "twin.7z"
    cards_create.pack_archive(root, packed, lambda: False)
    (archives.ARCHIVES_DIR / card["archiveName"]).write_bytes(packed.read_bytes())
    before = files_of(slug)
    assert before[0] == before[1] != before[2]

    r = put(lnt, slug, [3, 2, 1])
    assert r.status_code == 200, r.text
    assert [t["title"] for t in r.json()["card"]["tracks"]] == ["Episode 3", "Episode 2", "Episode 1"]
    assert files_of(slug) == before[::-1]
    images = images_of(slug, tmp_path / "y")
    assert images["3"] == icon_store.number_icon_bytes(7)
    assert images["1"] == icon_store.number_icon_bytes(1) and images["2"] == icon_store.number_icon_bytes(2)


@needs_ffmpeg
def test_a_failed_archive_reorder_changes_nothing(lnt, monkeypatch):
    slug = made_card(lnt, [1, 2, 3])
    card = archives.get_card_by_slug(slug)
    path = archives.ARCHIVES_DIR / card["archiveName"]
    before = path.read_bytes()
    save_marks(slug, card["tracks"][0]["duration"])
    was = saved(slug)
    with get_db() as db:
        row = dict(card_refresh.get_row(db, slug))

    real = card_refresh.os.replace
    state = {"done": False}

    def replace(src, dst):
        real(src, dst)
        if not state["done"] and str(dst).endswith(".7z"):
            state["done"] = True
            raise OSError("boom")

    monkeypatch.setattr(card_refresh.os, "replace", replace)
    assert put(lnt, slug, [3, 1, 2]).status_code == 500
    assert path.read_bytes() == before and saved(slug) == was
    with get_db() as db:
        assert dict(card_refresh.get_row(db, slug)) == row
    assert not list(archives.ARCHIVES_DIR.glob(".*"))
    # The card is free again.
    assert card_refresh.start_reorder(slug)
    card_refresh.end_reorder(slug)


@needs_ffmpeg
def test_reorder_is_refused_while_busy_and_for_other_cards(lnt):
    slug = made_card(lnt, [1, 2])
    assert put(lnt, slug, [2, 1], headers=A()).status_code == 403
    assert put(lnt, "nope", [2, 1]).status_code == 404
    assert card_refresh.start_reorder(slug)
    try:
        assert put(lnt, slug, [2, 1]).status_code == 409
        result = refresh(lnt, slug)
        assert (result["status"], result["message"]) == ("error", card_refresh.BUSY)
    finally:
        card_refresh.end_reorder(slug)
    with get_db() as db:
        db.execute("INSERT INTO abs_import_jobs (id, source_id, status, items_json, created_at, updated_at, kind, total, done, households_json) "
                   "VALUES ('j', '', 'running', ?, 0, 0, 'source', 1, 0, '[]')", (json.dumps([{"itemId": slug, "source": "podcast-refresh"}]),))
    assert put(lnt, slug, [2, 1]).status_code == 409
    with get_db() as db:
        db.execute("DELETE FROM abs_import_jobs WHERE id = 'j'")
    # A card that was not made in Lantern.
    card = archives.get_card_by_slug(slug)
    other = archives.ARCHIVES_DIR / "Uploaded.7z"
    import subprocess

    work = lnt.tmp / "other"
    root = card_refresh._unpack(archives.ARCHIVES_DIR / card["archiveName"], work)
    text = (root / "card.txt").read_text()
    (root / "card.txt").write_text(text.replace("lnt", "abc"))
    subprocess.run(["bsdtar", "--format", "7zip", "-cf", str(other), "-C", str(root.parent), "--", root.name], check=True)
    r = put(lnt, archives.slug_for_archive(other.name), [2, 1])
    assert r.status_code == 409 and r.json()["detail"].startswith("Duplicate this card first.")


@needs_ffmpeg
def test_refresh_keeps_a_rearranged_order(lnt):
    lnt.feed = [2, 1]
    slug = made_card(lnt, [1, 2])
    assert put(lnt, slug, [2, 1]).status_code == 200
    lnt.feed = [3, 2, 1]
    assert refresh(lnt, slug)["status"] == "refreshed"
    # The oldest drops out, the rest stays as set and the new one follows.
    assert [t["title"] for t in archives.get_card_by_slug(slug)["tracks"]] == ["Episode 2", "Episode 3"]
    lnt.feed = [4, 3, 2, 1]
    assert put(lnt, slug, [2, 1], archives.get_card_by_slug(slug)["card"]["TracksChangedAt"]).status_code == 200
    assert refresh(lnt, slug)["status"] == "refreshed"
    assert [t["title"] for t in archives.get_card_by_slug(slug)["tracks"]] == ["Episode 3", "Episode 4"]


# --- Audiobookshelf cards ------------------------------------------------------------------------


@pytest.fixture()
def abs_env(env):
    env.app.include_router(routes_card_details.router)
    env.app.include_router(routes_streams.router)
    return env


def row_of(slug):
    with get_db() as db:
        return abs_cards.get_row(db, slug)


def set_chapters(slug, chapters):
    with get_db() as db:
        db.execute("UPDATE abs_cards SET chapters = ? WHERE slug = ?", (json.dumps(chapters), slug))


def refresh_abs(slug):
    async def run():
        with get_db() as db:
            await abs_cards.refresh_abs_card(db, slug)

    asyncio.run(run())


def mark(title, start, end):
    return {"title": title, "start": start, "end": end}


def test_several_file_book_reorder(abs_env):
    slug = make(abs_env, item="li_multi")["slug"]
    set_chapters(slug, [mark("a", 0, 100), mark("b", 100, 300), mark("c", 300, 600)])
    with get_db() as db:
        db.execute("UPDATE abs_cards SET track_icons = ? WHERE slug = ?", (json.dumps({"3": "d" * 32}), slug))
    save_marks(slug, 100)

    r = put(abs_env, slug, [3, 1, 2])
    assert r.status_code == 200, r.text
    card = r.json()["card"]
    assert [t["title"] for t in card["tracks"]] == ["Chapter 2", "Renamed one", "Chapter 1"]
    row = row_of(slug)
    assert [t["ino"] for t in json.loads(row["tracks"])] == ["203", "201", "202"]
    assert [(c["title"], c["start"], c["end"]) for c in json.loads(row["chapters"])] == [("c", 0, 300), ("a", 300, 400), ("b", 400, 600)]
    assert json.loads(row["track_icons"]) == {"1": "d" * 32} and row["custom_order"] == 1
    progress, marks, titles, icons = saved(slug)
    assert progress[:2] == (1, 1.5) and marks == [400.5]
    assert titles == {"2": "Renamed one"} and icons == {"1": "c" * 32}
    version = int(float(card["card"]["TracksChangedAt"]) * 1000)
    assert card["tracks"][0]["audioUrl"] == f"/api/audio/{slug}/1/{version}"
    assert abs_env.get(f"/api/audio/{slug}/1/{version}", headers=ROOT()).status_code == 200
    assert abs_env.seen[-1].url.path.endswith("/file/203")
    assert abs_env.get(f"/api/audio/{slug}/1/1", headers=ROOT()).status_code == 404

    # A refresh with the same files changes nothing about the order.
    refresh_abs(slug)
    assert [t["ino"] for t in json.loads(row_of(slug)["tracks"])] == ["203", "201", "202"]
    assert row_of(slug)["tracks_changed_at"] == row["tracks_changed_at"]


def test_refresh_of_a_rearranged_book_with_other_files(abs_env, monkeypatch):
    slug = make(abs_env, item="li_multi")["slug"]
    assert put(abs_env, slug, [3, 1, 2]).status_code == 200
    with get_db() as db:
        db.execute("UPDATE abs_cards SET track_icons = ? WHERE slug = ?", (json.dumps({"1": "d" * 32, "2": "e" * 32}), slug))
        db.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                   "VALUES ('root', ?, 3, 2, 200, 0, 5)", (slug,))  # in file 202
    changed = row_of(slug)["tracks_changed_at"]
    real = test_abs_cards.item_json

    def other(item_id):
        item = real(item_id)
        files = item["media"]["audioFiles"]
        extra = {**files[0], "ino": "204", "duration": 50.0}
        item["media"]["audioFiles"] = [files[0], extra, files[1]]  # 201, new, 202; 203 is gone
        return item

    monkeypatch.setattr(test_abs_cards, "item_json", other)
    refresh_abs(slug)
    row = row_of(slug)
    assert [t["ino"] for t in json.loads(row["tracks"])] == ["201", "204", "202"]
    assert json.loads(row["track_icons"]) == {"1": "e" * 32}
    assert row["tracks_changed_at"] > changed
    with get_db() as db:
        assert db.execute("SELECT track_num FROM playback_progress").fetchone()[0] == 3


def test_one_file_book_reorder_keeps_times(abs_env):
    slug = make(abs_env)["slug"]
    set_chapters(slug, [mark("A", 0, 1000), mark("B", 1000, 2000), mark("C", 2000, 3600)])
    with get_db() as db:
        db.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                   "VALUES ('root', ?, 1, 1500, 3600, 0, 5)", (slug,))
        db.execute("INSERT INTO abs_bookmarks (user_id, card_slug, time, title, created_at) VALUES ('root', ?, 2500, 'x', 0)", (slug,))
        db.execute("INSERT INTO card_overrides (slug, track_titles, updated_at) VALUES (?, ?, 0)", (slug, json.dumps({"3": "Third"})))
        db.execute("UPDATE abs_cards SET track_icons = ? WHERE slug = ?", (json.dumps({"1": "d" * 32}), slug))

    r = put(abs_env, slug, [3, 1, 2])
    assert r.status_code == 200, r.text
    tracks = r.json()["card"]["tracks"]
    assert [(t["num"], t["title"], t["startSec"]) for t in tracks] == [(1, "Third", 2000), (2, "A", 0), (3, "B", 1000)]
    # One file: the address stays the short one.
    with get_db() as db:
        assert tuple(db.execute("SELECT track_num, position_sec, updated_at FROM playback_progress").fetchone()) == (1, 1500, 5)
        assert db.execute("SELECT time FROM abs_bookmarks").fetchone()[0] == 2500
    assert json.loads(row_of(slug)["track_icons"]) == {"2": "d" * 32}
    card = archives.get_card_by_slug(slug)
    assert card["tracks"][0]["audioUrl"] == f"/api/audio/{slug}/1"
    assert [c["title"] for c in chapter_marks(card)] == ["C", "A", "B"]
    assert from_stored(card, 1, 1500) == (3, 500)
    assert to_stored(card, 2, 1000) == (1, pytest.approx(999.95))
    assert from_stored(card, *to_stored(card, 2, 1000))[0] == 2

    # Finished is the end of the last chapter shown (B, ending at 2000), not of the file.
    assert finished_at(card, 1999, 3600) and not finished_at(card, 3599, 3600) and not finished_at(card, 1997, 3600)

    def beat(track, position, chapters):
        headers = {**ROOT(), **({"X-Lantern-Features": "chapters"} if chapters else {})}
        body = {"session_id": "s1", "card_slug": slug, "card_title": "t", "track_num": track, "track_title": "t",
                "position_sec": position, "duration_sec": 3600 if not chapters else 1000, "state": "paused"}
        assert abs_env.post("/api/streams/heartbeat", json=body, headers=headers).status_code == 200
        with get_db() as db:
            return tuple(db.execute("SELECT position_sec, is_finished FROM playback_progress").fetchone())

    assert beat(1, 3599, False) == (3599, 0)
    assert beat(1, 1999, False) == (1999, 1)
    assert beat(3, 1000, True) == (pytest.approx(1999.95), 1)
    assert beat(1, 1600, True) == (pytest.approx(3599.95), 0)

    with get_db() as db:
        db.execute("UPDATE playback_progress SET is_finished = 1, position_sec = 3600, total_sec = 3600")
        row = db.execute("SELECT * FROM playback_progress").fetchone()
    assert _in_progress(card, row)

    assert abs_env.post(f"/api/library/{slug}/mark-finished", headers=ROOT()).status_code == 200
    with get_db() as db:
        row = db.execute("SELECT * FROM playback_progress").fetchone()
    assert row["position_sec"] == pytest.approx(1999.95) and row["is_finished"] == 1
    assert not _in_progress(card, row)

    other = abs_env.get(f"/api/items/{slug}", headers=ROOT())
    assert other.status_code == 200, other.text
    assert [(c["id"], c["title"]) for c in other.json()["media"]["chapters"]] == [(0, "A"), (1, "B"), (2, "Third")]


def test_one_file_refresh_keeps_order(abs_env, monkeypatch):
    slug = make(abs_env)["slug"]
    assert put(abs_env, slug, [2, 1]).status_code == 200
    changed = row_of(slug)["tracks_changed_at"]
    refresh_abs(slug)
    assert [c["title"] for c in json.loads(row_of(slug)["chapters"])] == ["Two", "One"]
    assert row_of(slug)["tracks_changed_at"] == changed

    real = test_abs_cards.item_json

    def more(item_id):
        item = real(item_id)
        item["media"]["chapters"] = [mark("One", 0, 1800), mark("New", 1800, 2000), mark("Two", 2000, 3600)]
        return item

    with get_db() as db:
        db.execute("INSERT INTO card_overrides (slug, track_titles, updated_at) VALUES (?, ?, 0)",
                   (slug, json.dumps({"1": "was Two", "2": "was One"})))
    monkeypatch.setattr(test_abs_cards, "item_json", more)
    refresh_abs(slug)
    # "Two" changed its times, so it is another chapter now: it goes after what it follows in the source.
    assert [c["title"] for c in json.loads(row_of(slug)["chapters"])] == ["One", "New", "Two"]
    assert row_of(slug)["tracks_changed_at"] > changed
    with get_db() as db:
        assert json.loads(db.execute("SELECT track_titles FROM card_overrides").fetchone()[0]) == {"1": "was One"}
