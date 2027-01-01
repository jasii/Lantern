"""Cards made from Audiobookshelf books: creating them, artwork, the streaming proxy, refresh and delete.

Audiobookshelf is mocked. Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import asyncio
import io
import json
import os
import re

os.environ.setdefault("JWT_SECRET", "x" * 48)

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import abs_cards, abs_source_client, archives, artwork, auth, db, ratelimit
from backend import routes_abs, routes_abs_cards, routes_abs_sources, routes_library, routes_streams
from backend.db import get_db, hash_secret

KEY = "sekret-key-ABCD1234"
URL = "https://abs.example.test"
AUDIO = bytes(range(256)) * 4  # 1024 bytes


def png(size, left=(255, 0, 0), right=(0, 0, 255)):
    img = Image.new("RGB", size, left)
    img.paste(right, (size[0] // 2, 0, size[0], size[1]))
    out = io.BytesIO()
    img.save(out, "PNG")
    return out.getvalue()


STATE = {"title": "Book One", "cover": png((400, 400))}


def item_json(item_id):
    if item_id == "li_multi":
        files = [
            {"index": i, "ino": str(200 + i), "duration": 100.0 * i, "mimeType": "audio/mpeg", "metadata": {"filename": f"0{i}_part.mp3", "size": 1024}}
            for i in (1, 2, 3)
        ]
        chapters = [{"id": i, "start": 0, "end": 1, "title": f"Chapter {i}"} for i in range(3)]
    else:
        files = [{"index": 1, "ino": "111", "duration": 3600, "mimeType": "audio/mp4", "metadata": {"filename": "a.m4b", "size": 1024}}]
        chapters = [{"id": 0, "start": 0, "end": 1800, "title": "One"}, {"id": 1, "start": 1800, "end": 3600, "title": "Two"}]
    return {
        "id": item_id,
        "media": {
            "duration": sum(f["duration"] for f in files),
            "metadata": {
                "title": STATE["title"],
                "authors": [{"id": "au1", "name": "Ann Author"}],
                "genres": ["Fantasy"],
                "description": STATE.get("description", "<p>A <b>tale</b>.</p>"),
                "language": "English",
            },
            "chapters": chapters,
            "audioFiles": files,
        },
    }


def remote_handler(seen):
    def handle(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        path = request.url.path
        if request.headers.get("authorization") != f"Bearer {KEY}":
            return httpx.Response(401)
        m = re.fullmatch(r"/api/items/(li_\w+)", path)
        if m:
            return httpx.Response(200, json=item_json(m.group(1)))
        if re.fullmatch(r"/api/items/li_\w+/cover", path):
            if "li_nocover" in path:
                return httpx.Response(404)
            return httpx.Response(200, content=STATE["cover"], headers={"content-type": "image/png"})
        m = re.fullmatch(r"/api/items/(li_\w+)/file/(\d+)", path)
        if m:
            if m.group(2) == "999":
                return httpx.Response(404)
            rng = request.headers.get("range")
            if rng:
                lo, hi = re.fullmatch(r"bytes=(\d+)-(\d+)", rng).groups()
                lo, hi = int(lo), int(hi)
                return httpx.Response(
                    206,
                    stream=httpx.ByteStream(AUDIO[lo : hi + 1]),
                    headers={"content-type": "audio/mp4", "content-range": f"bytes {lo}-{hi}/{len(AUDIO)}", "content-length": str(hi - lo + 1), "accept-ranges": "bytes"},
                )
            return httpx.Response(200, stream=httpx.ByteStream(AUDIO), headers={"content-type": "application/octet-stream", "content-length": str(len(AUDIO))})
        return httpx.Response(404)

    return handle


@pytest.fixture()
def env(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    cache = tmp_path / "cache"
    cache.mkdir()
    for mod in (archives, abs_cards, routes_library):
        monkeypatch.setattr(mod, "CACHE_DIR", cache)
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "archives")
    ratelimit._attempts.clear()
    abs_cards._last_cards = []
    STATE.update(title="Book One", cover=png((400, 400)))
    STATE.pop("description", None)
    db.init_db()
    seen = []
    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(remote_handler(seen)))
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, name, role, admin in (("root", "root", "admin", 1), ("pa", "parentA", "parent", 0), ("pb", "parentB", "parent", 0)):
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
                (uid, name, hash_secret("pw"), role, admin),
            )
        for hid, owner in (("hA", "pa"), ("hB", "pb")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, ?, 0)", (hid, hid, owner))
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'owner', 0)", (hid, owner))
        conn.execute("UPDATE households SET auto_new_cards = 1 WHERE id = 'hA'")
        conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hA', 'root', 'parent', 0)")
        conn.execute("INSERT INTO abs_sources (id, name, base_url, api_key, created_at) VALUES ('src', 'Home', ?, ?, 0)", (URL, KEY))
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")
    app = FastAPI()
    for r in (routes_abs_cards.router, routes_abs_sources.router, routes_library.router, routes_abs.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.seen = seen
        c.cache = cache
        yield c


def bearer(uid, hid, role="parent"):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', role, household_id=hid)}"}


ROOT = lambda: bearer("root", "hA", "admin")  # noqa: E731
A = lambda: bearer("pa", "hA")  # noqa: E731
B = lambda: bearer("pb", "hB")  # noqa: E731


def make(client, item="li_1", **overrides):
    body = {"sourceId": "src", "itemId": item}
    if overrides:
        body["overrides"] = overrides
    r = client.post("/api/admin/abs-cards", json=body, headers=ROOT())
    assert r.status_code == 201, r.text
    return r.json()


def library(client, headers):
    r = client.get("/api/library", headers=headers)
    assert r.status_code == 200, r.text
    return r.json()["cards"]


# --- previewing tracks ---------------------------------------------------------------------------


def test_preview_tracks_match_the_created_card(env):
    for item in ("li_1", "li_multi"):
        r = env.get("/api/admin/abs-cards/preview-tracks", params={"source": "src", "item": item}, headers=ROOT())
        assert r.status_code == 200, r.text
        preview = r.json()["tracks"]
        slug = make(env, item=item)["slug"]
        with get_db() as conn:
            row = abs_cards.get_row(conn, slug)
        from backend.chapters import chapterize

        shown = chapterize(abs_cards.card_dict(row))["tracks"]
        assert [(t["num"], t["title"], t["duration"]) for t in preview] == [(t["num"], t["title"], t["duration"]) for t in shown]


def test_preview_tracks_numbering(env):
    one = env.get("/api/admin/abs-cards/preview-tracks", params={"source": "src", "item": "li_1"}, headers=ROOT()).json()["tracks"]
    assert [(t["num"], t["title"]) for t in one] == [(1, "One"), (2, "Two")]  # one file, split by chapter
    multi = env.get("/api/admin/abs-cards/preview-tracks", params={"source": "src", "item": "li_multi"}, headers=ROOT()).json()["tracks"]
    assert [t["num"] for t in multi] == [1, 2, 3] and multi[0]["title"] == "Chapter 0"  # one per file
    one_file_title = env.get("/api/admin/abs-cards/preview-tracks", params={"source": "src", "item": "li_1", "title": "X"}, headers=ROOT())
    assert one_file_title.status_code == 200


def test_preview_tracks_needs_admin_and_a_known_server(env):
    assert env.get("/api/admin/abs-cards/preview-tracks", params={"source": "src", "item": "li_1"}, headers=A()).status_code in (401, 403)
    assert env.get("/api/admin/abs-cards/preview-tracks", params={"source": "nope", "item": "li_1"}, headers=ROOT()).status_code == 404


# --- creating ------------------------------------------------------------------------------------


def test_create_makes_a_normal_card(env):
    out = make(env, title="  My Title ", age="4-7", category="Stories")
    slug = out["slug"]
    assert re.fullmatch(r"abs[A-Za-z0-9]{5}", out["cardId"])
    assert out["title"] == "My Title"
    assert out["tracks"] == 1 and out["duration"] == 3600
    with get_db() as conn:
        assert conn.execute("SELECT card_slug FROM abs_card_links WHERE source_id = 'src' AND item_id = 'li_1'").fetchone()[0] == slug
        # The household that gets new cards automatically has it; the other one does not.
        assert conn.execute("SELECT household_id FROM household_card_shares WHERE card_slug = ?", (slug,)).fetchall()[0][0] == "hA"
    cards = library(env, A())
    assert [c["slug"] for c in cards] == [slug]
    card = cards[0]
    assert card["card"]["CardID"] == out["cardId"] and card["card"]["Author"] == "Ann Author"
    assert card["card"]["Description"] == "A tale ." and card["card"]["Category"] == "Stories"
    assert card["card"]["AgeRange"] == "4-7" and card["card"]["Languages"] == "English"
    # Chapters stay marks on the card; the one file is the one track.
    assert [t["title"] for t in card["tracks"]] == ["My Title"]
    assert card["tracks"][0]["audioUrl"] == f"/api/audio/{slug}/1" and card["tracks"][0]["duration"] == 3600
    assert [c["title"] for c in card["chapters"]] == ["One", "Two"]
    assert card["coverUrl"].startswith(f"/cache/{slug}/") and card["downloadUrl"] == ""
    assert card["archiveSize"] == 1024
    assert library(env, B()) == []


def test_card_ids_are_unique_and_a_book_is_added_once(env):
    ids = {make(env, item=f"li_{n}")["cardId"] for n in ("a", "b", "c", "d", "e")}
    assert len(ids) == 5
    dup = env.post("/api/admin/abs-cards", json={"sourceId": "src", "itemId": "li_a"}, headers=ROOT())
    assert dup.status_code == 409 and dup.json()["detail"]["slug"].startswith("abs-")
    assert env.post("/api/admin/abs-cards", json={"sourceId": "nope", "itemId": "li_a"}, headers=ROOT()).status_code == 404


def test_new_card_id_avoids_archive_cards(env, monkeypatch):
    stamp = env.cache / "some-archive" / ".stamp.json"
    stamp.parent.mkdir()
    stamp.write_text(json.dumps({"card_data": {"card": {"CardID": "absAAAAA"}}}))
    seq = iter("AAAAA" "AAAAa" "BBBBB")
    monkeypatch.setattr(abs_cards.secrets, "choice", lambda alphabet: next(seq))
    monkeypatch.setattr(archives, "build_library", lambda: pytest.fail("a scan per new card"))
    with get_db() as conn:
        assert abs_cards.new_card_id(conn) == "absBBBBB"  # absAAAAA is taken, absAAAAa is the same id in other case


def test_batch_shares_one_taken_set(env):
    with get_db() as conn:
        taken = abs_cards.taken_card_ids(conn)
        ids = {abs_cards.new_card_id(conn, taken) for _ in range(20)}
    assert len(ids) == 20 and ids <= taken


def test_card_id_collision_retries_but_duplicate_book_does_not(env, monkeypatch):
    first = make(env)
    seq = iter(list(first["cardId"][3:]) + list("ZZZZZ"))
    monkeypatch.setattr(abs_cards.secrets, "choice", lambda alphabet: next(seq))
    with get_db() as conn:
        # A stale `taken` set does not know the first card's id: the insert collides and a new id is picked.
        slug = asyncio.run(abs_cards.create_abs_card(conn, "src", "li_other", taken=set()))
        assert conn.execute("SELECT card_id FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0] == "absZZZZZ"
        with pytest.raises(abs_cards.CardExists) as dup:
            asyncio.run(abs_cards.create_abs_card(conn, "src", "li_1"))
    assert dup.value.slug == first["slug"]


def test_file_per_chapter_book_uses_chapter_titles(env):
    out = make(env, item="li_multi")
    card = library(env, A())[0]
    assert out["tracks"] == 3
    assert [t["title"] for t in card["tracks"]] == ["Chapter 0", "Chapter 1", "Chapter 2"]
    assert [t["duration"] for t in card["tracks"]] == [100, 200, 300]
    # No archive file, so the card's size is its audio files' sizes added up.
    assert card["archiveSize"] == 3 * 1024


def test_missing_cover_still_makes_a_card(env):
    out = make(env, item="li_nocover")
    assert out["coverUrl"] is None


def test_admin_only(env):
    body = {"sourceId": "src", "itemId": "li_1"}
    assert env.post("/api/admin/abs-cards", json=body, headers=A()).status_code == 403
    assert env.post("/api/admin/abs-cards", json=body).status_code == 401
    assert env.delete("/api/admin/abs-cards/x", headers=A()).status_code == 403
    assert env.post("/api/admin/abs-cards/x/refresh", headers=A()).status_code == 403


# --- artwork -------------------------------------------------------------------------------------


def px(data, xy):
    return Image.open(io.BytesIO(data)).convert("RGB").getpixel(xy)


def test_portrait_cover_fills_the_card():
    art = artwork.compose_card_art(png((600, 900)))
    assert Image.open(io.BytesIO(art)).size == (638, 1011)
    r, g, b = px(art, (30, 500))
    assert r > 230 and b < 30  # left half stays sharp red all the way to the edge
    assert px(art, (600, 10))[2] > 230


def test_square_cover_gets_blurred_fill_and_is_centred():
    art = artwork.compose_card_art(png((400, 400)))
    assert Image.open(io.BytesIO(art)).size == (638, 1011)
    # Centre: the sharp picture fitted to the width.
    r, _, b = px(art, (100, 505))
    assert r > 230 and b < 30
    # Top corners: blurred, darkened copy (red left, blue right) but not the pure colour.
    r, _, b = px(art, (10, 10))
    assert r > b and r < 200
    r, _, b = px(art, (628, 10))
    assert b > r and b < 200
    # The colour changes gradually across the middle: no hard edge in the blurred background.
    row = [px(art, (x, 20))[0] for x in range(250, 390, 10)]
    assert max(abs(a - b) for a, b in zip(row, row[1:])) < 60
    # The picture fades into the fill instead of ending in a line.
    top = 1011 // 2 - 319
    assert px(art, (100, top + 1)) != px(art, (100, top + 40))


def test_landscape_cover_and_same_input_same_output():
    data = png((900, 400))
    art = artwork.compose_card_art(data)
    assert Image.open(io.BytesIO(art)).size == (638, 1011)
    assert art == artwork.compose_card_art(data)


def test_alpha_and_bad_pictures():
    img = Image.new("RGBA", (300, 300), (0, 0, 0, 0))
    out = io.BytesIO()
    img.save(out, "PNG")
    assert Image.open(io.BytesIO(artwork.compose_card_art(out.getvalue()))).size == (638, 1011)
    with pytest.raises(ValueError):
        artwork.compose_card_art(b"<svg/>")


def test_created_cover_is_served_to_the_household_only(env):
    slug = make(env)["slug"]
    cover = library(env, A())[0]["coverUrl"]
    r = env.get(cover, headers=A())
    assert r.status_code == 200 and Image.open(io.BytesIO(r.content)).size == (638, 1011)
    assert env.get(cover, headers=B()).status_code == 404
    assert env.get(cover).status_code == 401
    assert (env.cache / slug).is_dir()


# --- streaming proxy -----------------------------------------------------------------------------


def test_audio_is_proxied_with_range(env):
    slug = make(env)["slug"]
    r = env.get(f"/api/audio/{slug}/1", headers={**A(), "Range": "bytes=10-19"})
    assert r.status_code == 206
    assert r.content == AUDIO[10:20]
    assert r.headers["content-range"] == "bytes 10-19/1024"
    assert r.headers["content-length"] == "10"
    assert r.headers["content-type"] == "audio/mp4"
    assert r.headers["accept-ranges"] == "bytes"
    sent = [q for q in env.seen if q.url.path.endswith("/file/111")][-1]
    assert sent.headers["range"] == "bytes=10-19" and sent.headers["authorization"] == f"Bearer {KEY}"
    assert KEY not in json.dumps(dict(r.headers))
    full = env.get(f"/api/audio/{slug}/1", headers=A())
    assert full.status_code == 200 and full.content == AUDIO
    # An unexpected content type from the other server never reaches the player.
    assert full.headers["content-type"] == "audio/mp4"
    assert full.headers["x-content-type-options"] == "nosniff"


def test_audio_refused_for_unshared_household_and_bad_tracks(env):
    slug = make(env)["slug"]
    assert env.get(f"/api/audio/{slug}/1", headers=B()).status_code == 404
    assert env.get(f"/api/audio/{slug}/1").status_code == 401
    assert env.get(f"/api/audio/{slug}/2", headers=A()).status_code == 404
    assert env.get(f"/api/abs/stream/{slug}/1", headers=B()).status_code == 404
    assert not any(q.url.path.endswith("/file/111") for q in env.seen)


def test_audio_upstream_missing_is_404(env):
    slug = make(env)["slug"]
    with get_db() as conn:
        tracks = json.loads(conn.execute("SELECT tracks FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0])
        tracks[0]["ino"] = "999"
        conn.execute("UPDATE abs_cards SET tracks = ? WHERE slug = ?", (json.dumps(tracks), slug))
    assert env.get(f"/api/audio/{slug}/1", headers=A()).status_code == 404


def test_abs_compatible_api_plays_the_card(env):
    slug = make(env)["slug"]
    item = env.get(f"/api/items/{slug}", headers=A()).json()
    assert [c["title"] for c in item["media"]["chapters"]] == ["One", "Two"]
    assert item["media"]["chapters"][1]["start"] == 1800
    assert env.get(f"/api/items/{slug}", headers=B()).status_code == 404
    play = env.post(f"/api/items/{slug}/play", json={}, headers=A())
    assert play.status_code == 200, play.text
    track = play.json()["audioTracks"][0]
    r = env.get(track["contentUrl"], headers={**A(), "Range": "bytes=0-9"})
    assert r.status_code == 206 and r.content == AUDIO[:10]
    ino = track["ino"]
    assert env.get(f"/api/items/{slug}/file/{ino}", headers=A()).content == AUDIO
    assert env.get(f"/api/items/{slug}/file/{ino}", headers=B()).status_code == 404
    cover = env.get(f"/api/items/{slug}/cover", headers=A())
    assert cover.status_code == 200 and cover.headers["content-type"].startswith("image/")
    assert env.post(f"/api/items/{slug}/play", json={}, headers=B()).status_code == 404


# --- refresh and delete --------------------------------------------------------------------------


def test_refresh_keeps_overrides_and_updates_the_rest(env):
    slug = make(env, title="My Own Title")["slug"]
    with get_db() as conn:
        old_cover = conn.execute("SELECT cover_path FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0]
        conn.execute("UPDATE abs_cards SET description = 'stale', age = '4-7' WHERE slug = ?", (slug,))
    STATE.update(title="Renamed Upstream", cover=png((300, 300), left=(0, 255, 0)))
    r = env.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT())
    assert r.status_code == 200, r.text
    card = library(env, A())[0]
    assert card["card"]["Title"] == "My Own Title"  # set by hand: kept
    assert card["card"]["Description"] == "A tale ."  # from Audiobookshelf: updated
    assert card["card"]["AgeRange"] == "4-7"
    assert card["slug"] == slug and card["card"]["CardID"] == r.json()["cardId"]
    assert card["coverUrl"].split("/")[-1] != old_cover
    assert not (env.cache / slug / old_cover).exists()
    assert px(env.get(card["coverUrl"], headers=A()).content, (300, 500))[1] > 200
    assert env.post("/api/admin/abs-cards/abs-nope/refresh", headers=ROOT()).status_code == 404


def test_refresh_updates_untouched_title(env):
    slug = make(env)["slug"]
    STATE["title"] = "Renamed Upstream"
    env.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT())
    assert library(env, A())[0]["card"]["Title"] == "Renamed Upstream"


def test_delete_removes_everything(env):
    slug = make(env)["slug"]
    other = make(env, item="li_multi")["slug"]
    with get_db() as conn:
        conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hB', ?, 0)", (slug,))
        conn.execute("INSERT INTO up_next (user_id, card_slug, added_at) VALUES ('pa', ?, 0)", (slug,))
    assert env.delete(f"/api/admin/abs-cards/{slug}", headers=ROOT()).json() == {"ok": True}
    with get_db() as conn:
        for table in ("abs_cards", "abs_card_links", "household_card_shares", "up_next"):
            col = "card_slug" if table != "abs_cards" else "slug"
            assert conn.execute(f"SELECT COUNT(*) FROM {table} WHERE {col} = ?", (slug,)).fetchone()[0] == 0, table
        assert conn.execute("SELECT COUNT(*) FROM abs_cards WHERE slug = ?", (other,)).fetchone()[0] == 1
    assert not (env.cache / slug).exists()
    assert [c["slug"] for c in library(env, A())] == [other]
    assert env.get(f"/api/audio/{slug}/1", headers=A()).status_code == 404
    assert env.delete(f"/api/admin/abs-cards/{slug}", headers=ROOT()).status_code == 404
    # The book can be added again.
    make(env)


# --- robustness ----------------------------------------------------------------------------------


def test_unreadable_card_list_keeps_the_cover_folders(env, monkeypatch):
    import sqlite3

    slug = make(env)["slug"]
    assert [c["slug"] for c in archives.build_library()] == [slug]
    (env.cache / "abs-orphan").mkdir()
    os.utime(env.cache / "abs-orphan", (1, 1))

    def locked():
        raise sqlite3.OperationalError("database is locked")

    monkeypatch.setattr(abs_cards, "get_db", locked)
    cards = archives.build_library()
    assert [c["slug"] for c in cards] == [slug]  # not dropped
    assert (env.cache / slug).is_dir() and (env.cache / "abs-orphan").is_dir()


def test_missing_table_means_no_cards_and_old_orphans_are_pruned(env):
    (env.cache / "abs-orphan").mkdir()
    os.utime(env.cache / "abs-orphan", (1, 1))
    archives.build_library()
    assert not (env.cache / "abs-orphan").exists()


def test_removing_a_source_cleans_up_its_cards(env):
    slug = make(env)["slug"]
    assert (env.cache / slug).is_dir()
    assert env.delete("/api/admin/abs-sources/src", headers=ROOT()).status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM household_card_shares WHERE card_slug = ?", (slug,)).fetchone()[0] == 0
        assert conn.execute("SELECT COUNT(*) FROM abs_cards").fetchone()[0] == 0
    assert not (env.cache / slug).exists()


def test_history_survives_a_deleted_card(env):
    slug = make(env)["slug"]
    sid = env.post(f"/api/items/{slug}/play", json={}, headers=A()).json()["id"]
    with get_db() as conn:
        conn.execute(
            "INSERT INTO play_sessions (user_id, session_key, card_slug, card_title, started_at, last_at, listen_sec) VALUES ('pa', 'k', ?, 'Book One', 100, 200, 60)",
            (slug,),
        )
        assert conn.execute("SELECT COUNT(*) FROM active_streams WHERE card_slug = ?", (slug,)).fetchone()[0] == 1
    assert env.delete(f"/api/admin/abs-cards/{slug}", headers=ROOT()).status_code == 200
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM active_streams WHERE card_slug = ?", (slug,)).fetchone()[0] == 0
        assert conn.execute("SELECT COUNT(*) FROM play_sessions WHERE card_slug = ?", (slug,)).fetchone()[0] == 1
    sessions = env.get("/api/me/listening-sessions", headers=A())
    assert sessions.status_code == 200 and sessions.json()["sessions"][0]["displayTitle"] == "Book One"
    assert env.get("/api/me/listening-stats", headers=A()).status_code == 200
    assert env.post(f"/api/session/{sid}/sync", json={"timeListened": 5}, headers=A()).status_code == 404


def test_huge_or_bomb_pictures_are_refused(monkeypatch):
    big = io.BytesIO()
    Image.new("1", (7000, 7000)).save(big, "PNG")
    # Refused either way: avatar_photos lowers Pillow's own limit when it is imported, and then that wins.
    with pytest.raises(ValueError, match="too large|not a usable"):
        artwork.compose_card_art(big.getvalue())
    monkeypatch.setattr(Image, "MAX_IMAGE_PIXELS", 100)
    with pytest.raises(ValueError):
        artwork.compose_card_art(png((400, 400)))


def test_any_artwork_failure_still_makes_the_card(env, monkeypatch):
    def boom(data):
        raise RuntimeError("pillow exploded")

    monkeypatch.setattr(abs_cards, "compose_card_art", boom)
    assert make(env)["coverUrl"] is None


def test_abs_compat_item_has_a_neutral_path(env):
    slug = make(env)["slug"]
    item = env.get(f"/api/items/{slug}", headers=A()).json()
    assert item["path"] == f"/audiobookshelf/{slug}" and item["relPath"] == slug


def test_upload_dedupe_ignores_cards_without_an_archive(env, monkeypatch, tmp_path):
    from types import SimpleNamespace

    uploads = tmp_path / "up"
    uploads.mkdir()
    monkeypatch.setattr(routes_streams, "ARCHIVES_DIR", uploads)
    monkeypatch.setattr(routes_streams.subprocess, "run", lambda *a, **k: SimpleNamespace(returncode=0, stdout=""))
    monkeypatch.setattr(routes_streams, "read_card_meta", lambda p: {"CardID": "SAME1", "Title": "T"})
    monkeypatch.setattr(routes_streams, "build_library", lambda: [{"slug": "abs-x", "archiveName": "", "card": {"CardID": "SAME1"}}])
    monkeypatch.setattr(routes_streams, "index_single_archive", lambda p: {"slug": "new", "card": {"Title": "T"}})
    import backend.ai_suggest as ai_suggest

    monkeypatch.setattr(ai_suggest, "queue_upload", lambda slug: None)
    tmp = tmp_path / "in.7z"
    tmp.write_bytes(b"7z\xbc\xaf\x27\x1c")
    out = routes_streams.process_uploaded_archive(tmp, "card.7z", {"id": "root", "username": "root"}, "127.0.0.1")
    assert out.get("ok") is True and not out.get("skipped"), out


# --- the hidden art-shape flag -------------------------------------------------------------------


def flag_of(slug):
    with get_db() as conn:
        return conn.execute("SELECT art_needs_fix FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0]


def test_card_shape_check():
    check = artwork.needs_card_shape_fix
    assert check(png((400, 600))) is False  # 2:3 passes
    assert check(png((300, 400))) is True  # 3:4 loses more than 10% of its width
    assert check(png((400, 400))) is True
    assert check(png((600, 400))) is True
    assert check(b"not a picture") is None
    # A picture turned a quarter by EXIF is judged as it looks: 600x400 stored sideways is a 2:3 portrait.
    img = Image.new("RGB", (600, 400))
    exif = Image.Exif()
    exif[0x0112] = 6
    out = io.BytesIO()
    img.save(out, "JPEG", exif=exif)
    assert check(out.getvalue()) is False


def test_flag_is_set_when_a_card_is_made_and_kept_out_of_every_response(env):
    square = make(env)["slug"]
    STATE["cover"] = png((400, 600))
    tall = make(env, item="li_multi")["slug"]
    none = make(env, item="li_nocover")["slug"]
    assert (flag_of(square), flag_of(tall), flag_of(none)) == (1, 0, None)
    for headers in (ROOT(), A()):
        assert "needsfix" not in json.dumps(library(env, headers)).lower().replace("_", "")
    with get_db() as conn:
        assert "needsfix" not in json.dumps(abs_cards.card_dict(abs_cards.get_row(conn, square))).lower().replace("_", "")


def test_refresh_changes_the_flag_only_when_the_cover_is_fetched_again(env, monkeypatch):
    slug = make(env)["slug"]
    assert flag_of(slug) == 1
    STATE["cover"] = png((400, 600))
    assert env.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert flag_of(slug) == 0
    # A failed fetch keeps the picture and the flag.
    STATE["cover"] = png((400, 400))

    async def down(source, item_id):
        return None

    real = abs_cards._fetch_cover
    monkeypatch.setattr(abs_cards, "_fetch_cover", down)
    assert env.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert flag_of(slug) == 0
    monkeypatch.setattr(abs_cards, "_fetch_cover", real)
    # A picture chosen by hand is not fetched again, so its flag stays too.
    with get_db() as conn:
        abs_cards.set_custom_art(conn, slug, b"jpeg", True)
    assert env.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert flag_of(slug) == 1


def test_adding_the_column_marks_hand_picked_pictures_as_fine(env):
    one = make(env)["slug"]
    two = make(env, item="li_multi")["slug"]
    with get_db() as conn:
        conn.execute("UPDATE abs_cards SET cover_custom = 1 WHERE slug = ?", (two,))
        conn.execute("ALTER TABLE abs_cards DROP COLUMN art_needs_fix")
        abs_cards.init_abs_cards(conn)
    assert (flag_of(one), flag_of(two)) == (None, 0)


def test_backfill_checks_automatic_covers_without_touching_the_picture(env, monkeypatch):
    slug = make(env)["slug"]
    custom = make(env, item="li_multi")["slug"]
    with get_db() as conn:
        conn.execute("UPDATE abs_cards SET art_needs_fix = NULL")
        conn.execute("UPDATE abs_cards SET cover_custom = 1 WHERE slug = ?", (custom,))
        before = conn.execute("SELECT cover_path, updated_at FROM abs_cards WHERE slug = ?", (slug,)).fetchone()
    # Unreachable server: stays unchecked.
    real = abs_cards._fetch_cover

    async def down(source, item_id):
        return None

    monkeypatch.setattr(abs_cards, "_fetch_cover", down)
    asyncio.run(abs_cards.backfill_art_flags())
    assert flag_of(slug) is None
    monkeypatch.setattr(abs_cards, "_fetch_cover", real)
    asyncio.run(abs_cards.backfill_art_flags())
    assert flag_of(slug) == 1 and flag_of(custom) is None
    with get_db() as conn:
        assert tuple(conn.execute("SELECT cover_path, updated_at FROM abs_cards WHERE slug = ?", (slug,)).fetchone()) == tuple(before)


def test_backfill_does_not_overwrite_a_flag_set_meanwhile(env, monkeypatch):
    slug = make(env)["slug"]
    with get_db() as conn:
        conn.execute("UPDATE abs_cards SET art_needs_fix = NULL")
    real = abs_cards._fetch_cover

    async def slow(source, item_id):
        data = await real(source, item_id)
        with get_db() as conn:
            conn.execute("UPDATE abs_cards SET art_needs_fix = 0 WHERE slug = ?", (slug,))
        return data

    monkeypatch.setattr(abs_cards, "_fetch_cover", slow)
    asyncio.run(abs_cards.backfill_art_flags())
    assert flag_of(slug) == 0


# --- repair of descriptions the review screen cut to 200 characters ---------------------------------------------


def overrides_of(slug):
    with get_db() as conn:
        row = conn.execute("SELECT description, overrides FROM abs_cards WHERE slug = ?", (slug,)).fetchone()
    return row["description"], json.loads(row["overrides"])


def test_repair_restores_a_cut_description_and_leaves_real_edits(env):
    full = " ".join(f"word{n}" for n in range(120))  # well over 200 characters
    STATE["description"] = full
    cut_py = abs_cards._old_cut_python(full)
    cut_web = abs_cards._old_cut_web(full)
    assert cut_py.endswith("…") and cut_py == cut_web
    cut = make(env, description=cut_py)["slug"]
    edited = make(env, item="li_multi", description="My own words…")["slug"]
    plain = make(env, item="li_old")["slug"]
    asyncio.run(abs_cards.repair_cut_descriptions())
    assert overrides_of(cut) == (full, [])
    assert overrides_of(edited) == ("My own words…", ["description"])
    assert "description" not in overrides_of(plain)[1]
    # Run again: nothing changes.
    asyncio.run(abs_cards.repair_cut_descriptions())
    assert overrides_of(cut) == (full, [])


def test_repair_only_replaces_the_cut_text_it_checked(env, monkeypatch):
    full = " ".join(f"word{n}" for n in range(120))
    STATE["description"] = full
    slug = make(env, description=abs_cards._old_cut_python(full))["slug"]
    real = abs_source_client.get_item

    async def edited_meanwhile(*a, **k):
        item = await real(*a, **k)
        with get_db() as conn:
            conn.execute("UPDATE abs_cards SET description = 'Edited just now…' WHERE slug = ?", (slug,))
        return item

    monkeypatch.setattr(abs_source_client, "get_item", edited_meanwhile)
    asyncio.run(abs_cards.repair_cut_descriptions())
    assert overrides_of(slug)[0] == "Edited just now…"


def test_repair_leaves_a_card_alone_when_the_server_is_down(env, monkeypatch):
    full = " ".join(f"word{n}" for n in range(120))
    STATE["description"] = full
    cut = abs_cards._old_cut_python(full)
    slug = make(env, description=cut)["slug"]

    async def down(*a, **k):
        raise abs_source_client.AbsError("down")

    monkeypatch.setattr(abs_source_client, "get_item", down)
    asyncio.run(abs_cards.repair_cut_descriptions())
    assert overrides_of(slug) == (cut, ["description"])
