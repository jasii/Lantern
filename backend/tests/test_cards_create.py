"""Making a card from uploaded audio: drafts, validation, the background job and its result. Real ffmpeg makes the test audio,
so these tests are skipped when ffmpeg is not installed.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_cards_create.py
"""
import io
import json
import os
import shutil
import subprocess
import time
import zipfile

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import abs_cards, abs_import, archives, audio_prep, cards_create, db, ratelimit
from backend import routes_abs_import, routes_cards_create, routes_library
from backend.db import get_db, hash_secret
from backend.tests.test_abs_cards import A, ROOT, png

needs_ffmpeg = pytest.mark.skipif(not audio_prep.available(), reason="ffmpeg is not installed")


def make_audio(path, seconds=2, fmt="mp3", chapters=None, cover=None, freq=440):
    args = ["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i", f"sine=frequency={freq}:duration={seconds}"]
    meta = None
    if chapters:
        meta = path.with_suffix(".ffmeta")
        lines = [";FFMETADATA1"]
        for title, start, end in chapters:
            lines += ["[CHAPTER]", "TIMEBASE=1/1000", f"START={int(start * 1000)}", f"END={int(end * 1000)}", f"title={title}"]
        meta.write_text("\n".join(lines))
        args += ["-i", str(meta), "-map_metadata", "1"]
    if cover:
        pic = path.with_suffix(".cover.png")
        pic.write_bytes(cover)
        args += ["-i", str(pic), "-map", "0:a", "-map", f"{2 if chapters else 1}:v", "-id3v2_version", "3", "-disposition:v", "attached_pic"]
    codec = ["-c:a", "libmp3lame"] if fmt == "mp3" else ["-c:a", "aac", "-f", "ipod"]
    subprocess.run([*args, *codec, "-c:v", "copy", str(path)] if cover else [*args, *codec, str(path)], check=True)
    return path.read_bytes()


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
    abs_import._cancelled.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        for uid, name, role, admin in (("root", "root", "admin", 1), ("pa", "parentA", "parent", 0)):
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
                (uid, name, hash_secret("pw"), role, admin),
            )
        conn.execute("INSERT INTO households (id, name, owner_id, created_at, auto_new_cards) VALUES ('hA', 'hA', 'pa', 0, 1)")
        conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hA', 'pa', 'owner', 0)")
        conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hA', 'root', 'parent', 0)")
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")
    app = FastAPI()
    for r in (routes_cards_create.router, routes_abs_import.router, routes_library.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.tmp = tmp_path
        yield c


def upload(client, files, headers=None, path="/api/admin/cards/drafts"):
    return client.post(path, files=[("files", f) for f in files], headers=headers or ROOT())


def mp3(client, name="01 - First_Part.mp3", seconds=2, **kw):
    path = client.tmp / f"src-{name}"
    return (name, make_audio(path, seconds, "mp3", **kw), "audio/mpeg")


def wait(client, job_id, timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        r = client.get(f"/api/admin/abs-import/jobs/{job_id}", headers=ROOT())
        assert r.status_code == 200, r.text
        if r.json()["status"] != "running":
            return r.json()
        time.sleep(0.2)
    raise AssertionError("job did not finish")


def body(tracks, **extra):
    return {"title": "My Story", "author": "A. Writer", "category": "stories", "age": "4-7", "language": "English",
            "description": "A short story.", "tracks": tracks, **extra}


# ---------------------------------------------------------------------------
# Pure helpers
# ---------------------------------------------------------------------------


def test_split_plan_rules():
    chapters = [{"title": "One", "start": 0, "end": 100}, {"title": "Two", "start": 100, "end": 400}, {"title": "Three", "start": 400, "end": 1000}]
    whole = audio_prep.split_plan("Book", 1000, chapters, False)
    assert whole == [{"title": "Book", "start": 0.0, "end": 1000}]
    by_chapter = audio_prep.split_plan("Book", 1000, chapters, True)
    assert [p["title"] for p in by_chapter] == ["One", "Two", "Three"]
    # A chapter over the limit is cut into equal parts.
    parts = audio_prep.split_plan("Book", 1000, chapters, True, max_seconds=400)
    assert [p["title"] for p in parts] == ["One", "Two", "Three (1/2)", "Three (2/2)"]
    assert parts[2]["start"] == 400 and parts[2]["end"] == 700 and parts[3]["end"] == 1000
    # No chapters: one track, cut only when too long.
    assert len(audio_prep.split_plan("Book", 1000, [], True, max_seconds=300)) == 4
    assert len(audio_prep.split_plan("Book", 1000, [], False, max_seconds=300)) == 1
    # A lone chapter is not a split, and stray marks are dropped.
    stray = [{"title": "x", "start": 0, "end": 0.2}, {"title": "y", "start": 0, "end": 1000}]
    assert [p["title"] for p in audio_prep.split_plan("Book", 1000, stray, True)] == ["Book"]


def test_guess_title():
    assert cards_create.guess_title("01 - The_Fox.mp3") == "The Fox"
    assert cards_create.guess_title("Track 12. Bedtime.m4a") == "Bedtime"
    assert cards_create.guess_title("7.mp3") == "7"
    assert cards_create.guess_title("") == "Track"


def test_missing_ffmpeg_is_a_clear_error(monkeypatch, tmp_path):
    monkeypatch.setattr(audio_prep.shutil, "which", lambda name: None)
    with pytest.raises(audio_prep.AudioPrepError, match="ffmpeg"):
        audio_prep.probe(tmp_path / "x.mp3")


# ---------------------------------------------------------------------------
# Permissions
# ---------------------------------------------------------------------------


def test_everything_needs_the_server_admin(env):
    # A family with adding turned off is refused like anyone who is not the admin.
    with get_db() as conn:
        conn.execute("UPDATE households SET add_cards = 'off'")
    for method, path in (
        ("post", "/api/admin/cards/drafts"),
        ("post", "/api/admin/cards/drafts/0123456789abcdef/files"),
        ("get", "/api/admin/cards/drafts/0123456789abcdef"),
        ("delete", "/api/admin/cards/drafts/0123456789abcdef"),
        ("get", "/api/admin/cards/drafts/0123456789abcdef/cover"),
        ("post", "/api/admin/cards/drafts/0123456789abcdef/cover"),
        ("post", "/api/admin/cards/drafts/0123456789abcdef/make"),
    ):
        r = getattr(env, method)(path, headers=A())
        assert r.status_code == 403, (method, path, r.status_code)
        assert getattr(env, method)(path).status_code in (401, 403)


def test_unknown_or_malformed_draft_is_404(env):
    assert env.get("/api/admin/cards/drafts/0123456789abcdef", headers=ROOT()).status_code == 404
    assert env.get("/api/admin/cards/drafts/..%2F..%2Fetc", headers=ROOT()).status_code == 404
    assert env.delete("/api/admin/cards/drafts/0123456789abcdef", headers=ROOT()).status_code == 404


# ---------------------------------------------------------------------------
# Drafts
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_upload_lists_tracks_in_name_order(env):
    files = [mp3(env, "10 - Ten.mp3", 1), mp3(env, "02 - Two.mp3", 2), mp3(env, "1_One.mp3", 1)]
    r = upload(env, files)
    assert r.status_code == 201, r.text
    out = r.json()
    assert [t["title"] for t in out["tracks"]] == ["One", "Two", "Ten"]
    t = out["tracks"][1]
    assert set(t) == {"id", "name", "duration", "title", "hasChapters", "chapters", "splitMarks"}
    assert t["splitMarks"] is False and out["prefill"] is None
    assert t["name"] == "02 - Two.mp3" and 1.5 < t["duration"] < 2.6 and t["hasChapters"] is False
    assert out["cover"] == {"available": False, "source": None, "from": None, "upload": False, "embedded": False, "ai": False}
    more = upload(env, [mp3(env, "11 - Eleven.mp3")], path=f"/api/admin/cards/drafts/{out['draftId']}/files")
    assert more.status_code == 200 and len(more.json()["tracks"]) == 4
    assert env.get(f"/api/admin/cards/drafts/{out['draftId']}", headers=ROOT()).json()["tracks"][3]["title"] == "Eleven"


@needs_ffmpeg
def test_non_audio_is_rejected_and_nothing_is_kept(env):
    r = upload(env, [mp3(env), ("notes.txt", b"hello", "text/plain")])
    assert r.status_code == 415
    r = upload(env, [("fake.mp3", b"this is not audio at all", "audio/mpeg")])
    assert r.status_code == 415 and "fake.mp3" in r.json()["detail"]
    root = env.tmp / "card_drafts"
    assert not root.exists() or list(root.iterdir()) == []


@needs_ffmpeg
def test_zip_of_audio_and_zip_without_audio(env):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("book/02 - Two.mp3", mp3(env, "a.mp3")[1])
        zf.writestr("book/01 - One.mp3", mp3(env, "b.mp3")[1])
        zf.writestr("__MACOSX/book/._01 - One.mp3", b"junk")
        zf.writestr("book/readme.txt", b"hi")
        zf.writestr("../evil.mp3", b"not audio")
    r = upload(env, [("book.zip", buf.getvalue(), "application/zip")])
    # The path-traversal name is only a title source and is not audio, so the whole zip is refused.
    assert r.status_code == 415
    assert not (env.tmp / "evil.mp3").exists()
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("book/02 - Two.mp3", mp3(env, "a.mp3")[1])
        zf.writestr("book/01 - One.mp3", mp3(env, "b.mp3")[1])
        zf.writestr("book/readme.txt", b"hi")
    r = upload(env, [("book.zip", buf.getvalue(), "application/zip")])
    assert r.status_code == 201, r.text
    assert [t["title"] for t in r.json()["tracks"]] == ["One", "Two"]
    empty = io.BytesIO()
    with zipfile.ZipFile(empty, "w") as zf:
        zf.writestr("readme.txt", b"hi")
    assert upload(env, [("empty.zip", empty.getvalue(), "application/zip")]).status_code == 415


@needs_ffmpeg
def test_embedded_chapters_and_cover(env):
    chapters = [("Intro", 0, 2), ("Middle", 2, 5), ("End", 5, 6)]
    name = "story.m4b"
    path = env.tmp / "story.m4b"
    make_audio(path, 6, "m4a", chapters=chapters)
    info = audio_prep.probe(path)
    assert [c["title"] for c in info["chapters"]] == ["Intro", "Middle", "End"]
    r = upload(env, [(name, path.read_bytes(), "audio/mp4")])
    assert r.status_code == 201, r.text
    track = r.json()["tracks"][0]
    assert track["hasChapters"] is True and [c["title"] for c in track["chapters"]] == ["Intro", "Middle", "End"]

    pic = png((300, 300))
    tagged = mp3(env, "cover.mp3", cover=pic)
    assert audio_prep.extract_cover(env.tmp / "src-cover.mp3")
    out = upload(env, [tagged]).json()
    assert out["cover"] == {"available": True, "source": "embedded", "from": None, "upload": False, "embedded": True, "ai": False}
    got = env.get(f"/api/admin/cards/drafts/{out['draftId']}/cover", headers=ROOT())
    assert got.status_code == 200 and got.headers["content-type"] == "image/png"
    assert Image.open(io.BytesIO(got.content)).size == (300, 300)


@needs_ffmpeg
def test_cover_upload_validation(env):
    draft = upload(env, [mp3(env)]).json()["draftId"]
    url = f"/api/admin/cards/drafts/{draft}/cover"
    assert env.get(url, headers=ROOT()).status_code == 404
    assert env.post(url, files={"file": ("c.png", b"not a picture", "image/png")}, headers=ROOT()).status_code == 422
    assert env.post(url, files={"file": ("c.txt", b"", "text/plain")}, headers=ROOT()).status_code == 422
    assert env.post(url, headers=ROOT()).status_code == 422
    assert env.post(url, files={"file": ("c.png", b"0" * (11 * 1024 * 1024), "image/png")}, headers=ROOT()).status_code == 413
    ok = env.post(url, files={"file": ("c.png", png((400, 400)), "image/png")}, headers=ROOT())
    assert ok.status_code == 200 and ok.json() == {"cover": {"available": True, "source": "upload", "from": None, "upload": True, "embedded": False, "ai": False}}
    got = env.get(url, headers=ROOT())
    assert got.headers["content-type"] == "image/jpeg" and Image.open(io.BytesIO(got.content)).size[1] > Image.open(io.BytesIO(got.content)).size[0]


@needs_ffmpeg
def test_delete_and_old_drafts_are_removed(env):
    draft = upload(env, [mp3(env)]).json()["draftId"]
    folder = env.tmp / "card_drafts" / draft
    assert folder.is_dir()
    other = upload(env, [mp3(env)]).json()["draftId"]
    old = time.time() - 25 * 3600
    os.utime(folder / "draft.json", (old, old))
    assert cards_create.cleanup_drafts() == 1
    assert not folder.exists() and (env.tmp / "card_drafts" / other).is_dir()
    assert env.delete(f"/api/admin/cards/drafts/{other}", headers=ROOT()).json() == {"ok": True}
    assert not (env.tmp / "card_drafts" / other).exists()


# ---------------------------------------------------------------------------
# Making the card
# ---------------------------------------------------------------------------


def make_card(env, files, tracks_for, **extra):
    draft = upload(env, files).json()
    tracks = tracks_for(draft["tracks"])
    r = env.post(f"/api/admin/cards/drafts/{draft['draftId']}/make", json=body(tracks, **extra), headers=ROOT())
    assert r.status_code == 201, r.text
    return draft, wait(env, r.json()["jobId"])


@needs_ffmpeg
def test_make_writes_a_normal_card(env):
    files = [mp3(env, "01 - Alpha.mp3", 2), mp3(env, "02 - Beta.mp3", 3)]
    draft, job = make_card(
        env, files, lambda ts: [{"id": ts[1]["id"], "title": "Second first", "iconNum": 7}, {"id": ts[0]["id"], "title": "", "iconNum": None}]
    )
    assert job["status"] == "done" and job["kind"] == "create"
    assert job["counts"] == {"created": 1, "exists": 0, "error": 0}
    result = job["results"][0]
    assert result["status"] == "created" and result["itemId"] == draft["draftId"]
    slug = result["slug"]
    # The draft is gone, the archive is there.
    assert not (env.tmp / "card_drafts" / draft["draftId"]).exists()
    assert list((env.tmp / "archives").glob("*.7z"))

    cards = {c["slug"]: c for c in archives.build_library()}
    card = cards[slug]
    assert card["card"]["Title"] == "My Story" and card["card"]["Author"] == "A. Writer"
    assert card["card"]["Category"] == "stories" and card["card"]["AgeRange"] == "4-7" and card["card"]["Languages"] == "English"
    assert card["card"]["CardID"] == result["cardId"]
    assert [t["title"] for t in card["tracks"]] == ["Second first", "Alpha"]
    assert all(t["audioMember"] and t["audioMember"].endswith(".mp3") for t in card["tracks"])
    # Chosen icon for track 1 (number 7), the default number icon for track 2, and a generated cover.
    assert all(t["iconUrl"] for t in card["tracks"])
    assert card["coverUrl"]
    cover = env.tmp / "cache" / card["cacheRoot"] / "images" / "cover_image.jpg"
    assert Image.open(cover).size == (638, 1011)
    first, second = (env.tmp / "cache" / card["cacheRoot"] / "images" / n for n in ("1.png", "2.png"))
    assert first.read_bytes() != second.read_bytes()
    # Shared with the household that gets new cards automatically.
    with get_db() as conn:
        assert conn.execute("SELECT 1 FROM household_card_shares WHERE card_slug = ?", (slug,)).fetchone()
    # The job is in the shared jobs list.
    listed = env.get("/api/admin/abs-import/jobs", headers=ROOT()).json()["jobs"]
    assert any(j["id"] == job["id"] and j["kind"] == "create" for j in listed)


@needs_ffmpeg
def test_slugs_and_card_ids_are_unique(env):
    seen_slugs, seen_ids = set(), set()
    for _ in range(3):
        _draft, job = make_card(env, [mp3(env, "a.mp3", 1)], lambda ts: [{"id": ts[0]["id"], "title": "Same", "iconNum": None}])
        assert job["status"] == "done", job
        r = job["results"][0]
        assert r["status"] == "created"
        seen_slugs.add(r["slug"])
        seen_ids.add(r["cardId"])
    assert len(seen_slugs) == 3 and len(seen_ids) == 3
    assert len(list((env.tmp / "archives").glob("*.7z"))) == 3


@needs_ffmpeg
def test_split_chapters_and_uploaded_cover(env):
    path = env.tmp / "story.m4b"
    make_audio(path, 6, "m4a", chapters=[("Intro", 0, 2), ("Middle", 2, 5), ("End", 5, 6)])
    draft = upload(env, [("story.m4b", path.read_bytes(), "audio/mp4")]).json()
    did = draft["draftId"]
    assert env.post(f"/api/admin/cards/drafts/{did}/cover", files={"file": ("c.png", png((500, 500)), "image/png")}, headers=ROOT()).status_code == 200
    r = env.post(
        f"/api/admin/cards/drafts/{did}/make",
        json=body([{"id": draft["tracks"][0]["id"], "title": "Story", "iconNum": 9}], splitChapters=True, normalise=True, coverDraft="upload"),
        headers=ROOT(),
    )
    assert r.status_code == 201, r.text
    job = wait(env, r.json()["jobId"])
    assert job["status"] == "done" and job["results"][0]["status"] == "created", job
    card = {c["slug"]: c for c in archives.build_library()}[job["results"][0]["slug"]]
    assert [t["title"] for t in card["tracks"]] == ["Intro", "Middle", "End"]
    assert [round(t["duration"]) for t in card["tracks"]] == [2, 3, 1]
    assert card["coverUrl"]


@needs_ffmpeg
def test_make_validation(env):
    draft = upload(env, [mp3(env)]).json()
    did, tid = draft["draftId"], draft["tracks"][0]["id"]
    url = f"/api/admin/cards/drafts/{did}/make"
    assert env.post(url, json=body([{"id": "nope", "title": ""}]), headers=ROOT()).status_code == 400
    assert env.post(url, json=body([]), headers=ROOT()).status_code == 422
    assert env.post(url, json={**body([{"id": tid}]), "title": "  "}, headers=ROOT()).status_code == 422
    assert env.post(url, json=body([{"id": tid, "iconNum": 101}]), headers=ROOT()).status_code == 422
    assert env.post(url, json=body([{"id": tid}], coverDraft="bogus"), headers=ROOT()).status_code == 422
    assert env.post("/api/admin/cards/drafts/0123456789abcdef/make", json=body([{"id": tid}]), headers=ROOT()).status_code == 404
    # Nothing was started, and the draft is still there.
    assert env.get("/api/admin/abs-import/jobs", headers=ROOT()).json()["jobs"] == []
    assert env.get(f"/api/admin/cards/drafts/{did}", headers=ROOT()).status_code == 200


@needs_ffmpeg
def test_failed_job_keeps_the_draft(env, monkeypatch):
    draft = upload(env, [mp3(env)]).json()

    def boom(*a, **k):
        raise audio_prep.AudioPrepError("An audio file could not be read or converted")

    monkeypatch.setattr(audio_prep, "to_mp3", boom)
    r = env.post(f"/api/admin/cards/drafts/{draft['draftId']}/make", json=body([{"id": draft["tracks"][0]["id"]}]), headers=ROOT())
    job = wait(env, r.json()["jobId"])
    assert job["status"] == "done" and job["counts"]["error"] == 1
    assert job["results"][0]["message"] == "An audio file could not be read or converted"
    assert (env.tmp / "card_drafts" / draft["draftId"]).is_dir()
    assert not list((env.tmp / "archives").glob("*.7z")) and not list((env.tmp / "archives").glob(".create_*"))
    assert not list((env.tmp / "card_drafts" / draft["draftId"]).glob("work-*"))


@needs_ffmpeg
def test_cancel_and_one_create_job_at_a_time(env, monkeypatch):
    draft = upload(env, [mp3(env)]).json()
    started = []

    def slow(path, dst, normalise=False, start=None, end=None, cancel=None):
        started.append(1)
        while not cancel():
            time.sleep(0.05)
        raise audio_prep.Cancelled()

    monkeypatch.setattr(audio_prep, "to_mp3", slow)
    url = f"/api/admin/cards/drafts/{draft['draftId']}/make"
    first = env.post(url, json=body([{"id": draft["tracks"][0]["id"]}]), headers=ROOT())
    assert first.status_code == 201
    job_id = first.json()["jobId"]
    end = time.time() + 10
    while not started and time.time() < end:
        time.sleep(0.05)
    assert env.post(url, json=body([{"id": draft["tracks"][0]["id"]}]), headers=ROOT()).status_code == 409
    cancelled = env.post(f"/api/admin/abs-import/jobs/{job_id}/cancel", headers=ROOT())
    assert cancelled.status_code == 200 and cancelled.json()["status"] == "cancelled"
    end = time.time() + 10
    while time.time() < end and any(not t.done() for t in abs_import._tasks.values()):
        time.sleep(0.05)
    assert (env.tmp / "card_drafts" / draft["draftId"]).is_dir()
    assert not list((env.tmp / "card_drafts" / draft["draftId"]).glob("work-*"))
    assert not list((env.tmp / "archives").glob("*.7z"))


@needs_ffmpeg
def test_create_job_does_not_block_an_import(env):
    with get_db() as conn:
        job = cards_create.create_job(conn, "0123456789abcdef", {"title": "x"}, "root", 1)
        assert abs_import.running_job(conn, "create")["id"] == job
        assert abs_import.running_job(conn) is None


# ---------------------------------------------------------------------------
# Splitting: pauses to marks
# ---------------------------------------------------------------------------


def quiet(where, length=4.0):
    return (where - length / 2, where + length / 2)


def test_pauses_become_marks():
    marks = audio_prep.silences_to_marks([quiet(100), quiet(200, 2.0), quiet(300, 1.3)], 400, 3.0)
    assert marks == [{"title": "Part 1", "start": 0.0, "end": 100}, {"title": "Part 2", "start": 100, "end": 400}]
    assert [m["start"] for m in audio_prep.silences_to_marks([quiet(100), quiet(200, 2.0), quiet(300, 1.3)], 400, 2.0)] == [0, 100, 200]
    assert [m["start"] for m in audio_prep.silences_to_marks([quiet(100), quiet(200, 2.0), quiet(300, 1.3)], 400, 1.2)] == [0, 100, 200, 300]
    # Nothing to cut: no list at all, not one piece.
    assert audio_prep.silences_to_marks([], 400, 1.2) == []
    assert audio_prep.silences_to_marks([quiet(10)], 400, 1.2) == []  # a short first piece joins the one after
    assert audio_prep.silences_to_marks([quiet(390)], 400, 1.2) == []  # a short last piece joins the one before


def test_short_pieces_are_joined_and_do_not_snowball():
    marks = audio_prep.silences_to_marks([quiet(100), quiet(110), quiet(200)], 300, 1.2)
    assert [m["start"] for m in marks] == [0, 110, 200]  # the 10 s piece went to the one before it
    often = audio_prep.silences_to_marks([quiet(t) for t in range(10, 600, 10)], 600, 1.2)
    assert len(often) > 10 and all(m["end"] - m["start"] >= 30 for m in often)
    assert often[0]["start"] == 0 and often[-1]["end"] == 600
    assert all(a["end"] == b["start"] for a, b in zip(often, often[1:]))


def test_too_many_pieces_keeps_the_longest_pauses():
    pauses = [quiet(60 * n, 5.0 if n % 2 else 3.0) for n in range(1, 500)]
    marks = audio_prep.silences_to_marks(pauses, 60 * 500, 1.2)
    assert len(marks) == 200 and marks[-1]["title"] == "Part 200"
    assert all(round(m["start"] / 60) % 2 == 1 for m in marks[1:])  # only the 5 s ones


# ---------------------------------------------------------------------------
# Splitting: the routes
# ---------------------------------------------------------------------------


def make_quiet_audio(path, seconds, gaps):
    """A tone with silences at `gaps` (start, end)."""
    hush = "+".join(f"between(t,{a},{b})" for a, b in gaps)
    subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i",
         f"aevalsrc=if({hush.replace(',', chr(92) + ',')}\\,0\\,0.5*sin(2*PI*440*t)):s=8000:d={seconds}", str(path)],
        check=True,
    )
    return path.read_bytes()


def parent():
    with get_db() as conn:
        conn.execute("UPDATE households SET add_cards = 'ask'")
    return A()


def one_track(env, seconds=6, chapters=None, headers=None):
    path = env.tmp / "one.m4b"
    make_audio(path, seconds, "m4a", chapters=chapters)
    out = upload(env, [("one.m4b", path.read_bytes(), "audio/mp4")], headers=headers).json()
    return out["draftId"], out["tracks"][0]["id"]


def put_marks(env, did, tid, *marks):
    body_ = {"marks": [{"title": t, "start": s} for t, s in marks]}
    return env.put(f"/api/admin/cards/drafts/{did}/tracks/{tid}/marks", json=body_, headers=ROOT())


@needs_ffmpeg
def test_track_audio_with_ranges(env):
    did, tid = one_track(env)
    url = f"/api/admin/cards/drafts/{did}/tracks/{tid}/audio"
    whole = env.get(url, headers=ROOT())
    assert whole.status_code == 200 and whole.headers["content-type"] == "audio/mp4"
    assert whole.headers["cache-control"] == "private, no-store"
    part = env.get(url, headers={**ROOT(), "Range": "bytes=10-19"})
    assert part.status_code == 206 and part.content == whole.content[10:20]
    for bad in ("nope", "..%2Fdraft.json", "draft.json"):
        assert env.get(f"/api/admin/cards/drafts/{did}/tracks/{bad}/audio", headers=ROOT()).status_code == 404


@needs_ffmpeg
def test_another_familys_draft_is_404_everywhere(env):
    did, tid = one_track(env)  # the server admin's, with no family
    headers = parent()
    base = f"/api/admin/cards/drafts/{did}"
    plan_body = {"tracks": [{"id": tid}]}
    marks_body = {"marks": []}
    for method, path, sent in (
        ("get", f"{base}/tracks/{tid}/audio", None),
        ("post", f"{base}/tracks/{tid}/pauses", None),
        ("get", f"{base}/tracks/{tid}/pauses", None),
        ("put", f"{base}/tracks/{tid}/marks", marks_body),
        ("post", f"{base}/plan", plan_body),
        ("post", f"{base}/separate", None),
    ):
        r = env.request(method.upper(), path, json=sent, headers=headers)
        assert r.status_code == 404, (method, path, r.status_code, r.text)
        assert env.request(method.upper(), path, json=sent).status_code in (401, 403)
    # A parent's own draft works, but separating it is for the server admin.
    own, own_tid = one_track(env, headers=headers)
    assert env.get(f"/api/admin/cards/drafts/{own}/tracks/{own_tid}/audio", headers=headers).status_code == 200
    assert env.post(f"/api/admin/cards/drafts/{own}/plan", json={"tracks": [{"id": own_tid}]}, headers=headers).status_code == 200
    assert env.post(f"/api/admin/cards/drafts/{own}/separate", headers=headers).status_code == 403


def wait_pauses(env, url, timeout=30):
    end = time.time() + timeout
    while time.time() < end:
        out = env.get(url, headers=ROOT()).json()
        if out["state"] != "running":
            return out
        time.sleep(0.1)
    raise AssertionError("still looking")


@needs_ffmpeg
def test_looking_for_pauses(env, monkeypatch):
    path = env.tmp / "talk.mp3"
    audio = make_quiet_audio(path, 120, [(40, 44), (80, 81.5)])
    out = upload(env, [("talk.mp3", audio, "audio/mpeg")]).json()
    did, tid = out["draftId"], out["tracks"][0]["id"]
    url = f"/api/admin/cards/drafts/{did}/tracks/{tid}/pauses"
    empty = {"low": [], "medium": [], "high": []}
    assert env.get(url, headers=ROOT()).json() == {"state": "none", "message": "", "options": empty}
    before = cards_create.draft_bytes(did)
    assert env.post(url, headers=ROOT()).json()["state"] in ("running", "done")
    done = wait_pauses(env, url)
    assert done["state"] == "done", done
    assert [round(m["start"]) for m in done["options"]["low"]] == [0, 42]
    assert [round(m["start"]) for m in done["options"]["medium"]] == [0, 42]
    assert [round(m["start"]) for m in done["options"]["high"]] == [0, 42, 81]
    # Kept in the draft, not counted as the family's audio, and not looked for again.
    assert (env.tmp / "card_drafts" / did / f"pauses-{tid}.json").is_file()
    assert cards_create.draft_bytes(did) == before
    monkeypatch.setattr(audio_prep, "silences", lambda *a, **k: pytest.fail("looked again"))
    assert env.post(url, headers=ROOT()).json() == done
    assert env.get(f"/api/admin/cards/drafts/{did}/tracks/nope/pauses", headers=ROOT()).status_code == 404


@needs_ffmpeg
def test_pauses_one_at_a_time_errors_and_deleted_draft(env, monkeypatch):
    did, tid = one_track(env)
    other, other_tid = one_track(env)
    url = f"/api/admin/cards/drafts/{did}/tracks/{tid}/pauses"
    second = f"/api/admin/cards/drafts/{other}/tracks/{other_tid}/pauses"
    started, ended = [], []

    def slow(path, duration, cancel=None):
        started.append(path)
        while not cancel():
            time.sleep(0.02)
        ended.append(path)
        raise audio_prep.Cancelled()

    monkeypatch.setattr(audio_prep, "silences", slow)
    for u in (url, url, second):
        assert env.post(u, headers=ROOT()).json()["state"] == "running"
    time.sleep(0.3)
    assert len(started) == 1  # the second waits its turn, the first was asked for once
    # Deleting the draft stops its search and leaves nothing behind.
    assert env.delete(f"/api/admin/cards/drafts/{did}", headers=ROOT()).status_code == 200
    end = time.time() + 10
    while len(started) < 2 and time.time() < end:
        time.sleep(0.05)
    assert len(ended) == 1 and len(started) == 2
    assert not (env.tmp / "card_drafts" / did).exists()
    env.delete(f"/api/admin/cards/drafts/{other}", headers=ROOT())
    end = time.time() + 10
    while len(ended) < 2 and time.time() < end:
        time.sleep(0.05)
    assert len(ended) == 2

    def broken(path, duration, cancel=None):
        raise audio_prep.AudioPrepError("An audio file could not be read or converted")

    monkeypatch.setattr(audio_prep, "silences", broken)
    did, tid = one_track(env)
    url = f"/api/admin/cards/drafts/{did}/tracks/{tid}/pauses"
    env.post(url, headers=ROOT())
    failed = wait_pauses(env, url)
    assert failed["state"] == "error" and failed["message"] == "An audio file could not be read or converted"
    monkeypatch.setattr(audio_prep, "silences", lambda *a, **k: [])
    env.post(url, headers=ROOT())  # tries again
    assert wait_pauses(env, url)["state"] == "done"


@needs_ffmpeg
def test_marks_set_and_put_back(env):
    did, tid = one_track(env, 10, chapters=[("A", 0, 5), ("B", 5, 10)])
    r = put_marks(env, did, tid, ("  Second  ", 6), ("x" * 300, 3), ("", 8))
    assert r.status_code == 200, r.text
    track = r.json()["tracks"][0]
    assert track["splitMarks"] is True and track["hasChapters"] is True
    assert [(c["title"], c["start"]) for c in track["chapters"]] == [("Intro", 0), ("x" * 200, 3), ("Second", 6), ("Part 4", 8)]
    assert [c["end"] for c in track["chapters"]][:3] == [3, 6, 8] and abs(track["chapters"][3]["end"] - track["duration"]) < 0.01
    # A first mark within a second of the start is the start.
    again = put_marks(env, did, tid, ("One", 1), ("Two", 4)).json()["tracks"][0]["chapters"]
    assert [(c["title"], c["start"], c["end"]) for c in again][0] == ("One", 0, 4) and len(again) == 2
    for marks, named in (
        ((("a", 0), ("late", 99)), "1:39"),
        ((("a", 0), ("early", -2)), "early"),
        ((("a", 0), ("end", track["duration"])), "end"),
        ((("a", 2), ("close", 2.5)), "close"),
        ((("a", 0),), "between 2 and 500"),
    ):
        bad = put_marks(env, did, tid, *marks)
        assert bad.status_code == 400 and named in bad.json()["detail"], (marks, bad.text)
    assert put_marks(env, did, tid, *[("", n) for n in range(501)]).status_code == 422
    assert put_marks(env, did, "nope", ("a", 0), ("b", 3)).status_code == 404
    # The file's own chapters come back, after any number of changes.
    back = put_marks(env, did, tid).json()["tracks"][0]
    assert back["splitMarks"] is False and [c["title"] for c in back["chapters"]] == ["A", "B"]


@needs_ffmpeg
def test_plan_follows_each_tracks_split(env, monkeypatch):
    did, tid = one_track(env, 10, chapters=[("A", 0, 5), ("B", 5, 10)])
    url = f"/api/admin/cards/drafts/{did}/plan"

    def titles(split_chapters, **track):
        r = env.post(url, json={"tracks": [{"id": tid, "title": "Book", **track}], "splitChapters": split_chapters}, headers=ROOT())
        assert r.status_code == 200, r.text
        assert r.json()["total"] == len(r.json()["tracks"])
        return [t["title"] for t in r.json()["tracks"]]

    assert titles(False) == ["Book"] and titles(True) == ["A", "B"]  # no `split`: as before
    assert titles(True, split=False) == ["Book"] and titles(False, split=True) == ["A", "B"]
    put_marks(env, did, tid, ("x", 0), ("y", 2), ("z", 4))
    # With marks, the pieces are the marks, with no cutting of long ones.
    monkeypatch.setattr(audio_prep.split_plan, "__defaults__", (1.0,))
    assert titles(False, split=True) == ["x", "y", "z"] and titles(True) == ["x", "y", "z"]
    assert titles(True, split=False) == ["Book"] and titles(False) == ["Book"]
    r = env.post(url, json={"tracks": [{"id": tid, "title": "Book"}]}, headers=ROOT()).json()
    only = {"trackId": tid, "title": "Book", "start": 0.0, "end": r["tracks"][0]["end"], "guess": "Book", "unnamed": False, "icon": None}
    assert r == {"tracks": [only], "total": 1, "canName": False}
    assert 9.9 < r["tracks"][0]["end"] < 10.2
    assert env.post(url, json={"tracks": [{"id": "nope"}]}, headers=ROOT()).status_code == 400
    assert env.post(url, json={"tracks": []}, headers=ROOT()).status_code == 422
    monkeypatch.setattr(cards_create, "MAX_CARD_TRACKS", 2)
    over = env.post(url, json={"tracks": [{"id": tid, "split": True}]}, headers=ROOT())
    assert over.status_code == 400 and "at most 2" in over.json()["detail"]


@needs_ffmpeg
def test_make_writes_the_marks_and_marks_wait_for_it(env, monkeypatch):
    did, tid = one_track(env, 6)
    put_marks(env, did, tid, ("One", 0), ("Two", 2), ("Three", 4))
    real = audio_prep.to_mp3
    gate, refused = [], []

    def slow(*args, **kw):
        while not gate:
            time.sleep(0.02)
        real(*args, **kw)

    monkeypatch.setattr(audio_prep, "to_mp3", slow)
    r = env.post(f"/api/admin/cards/drafts/{did}/make", json=body([{"id": tid, "split": True}]), headers=ROOT())
    assert r.status_code == 201, r.text
    refused.append(put_marks(env, did, tid, ("a", 0), ("b", 3)).status_code)
    refused.append(env.post(f"/api/admin/cards/drafts/{did}/separate", headers=ROOT()).status_code)
    gate.append(1)
    job = wait(env, r.json()["jobId"])
    assert refused == [409, 400]  # one track cannot be separated anyway
    card = {c["slug"]: c for c in archives.build_library()}[job["results"][0]["slug"]]
    assert [t["title"] for t in card["tracks"]] == ["One", "Two", "Three"]
    assert [round(t["duration"]) for t in card["tracks"]] == [2, 2, 2]


@needs_ffmpeg
def test_separate_makes_a_draft_per_track(env):
    tagged = env.tmp / "tagged.mp3"
    pic = env.tmp / "pic.png"
    pic.write_bytes(png((300, 300)))
    subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=duration=2", "-i", str(pic), "-map", "0:a", "-map", "1:v",
         "-c:v", "copy", "-disposition:v", "attached_pic", "-id3v2_version", "3", "-metadata", "title=The Real Title",
         "-metadata", "album_artist=Some Author", str(tagged)],
        check=True,
    )
    files = [("02 - Plain.mp3", mp3(env, "p.mp3", 1)[1], "audio/mpeg"), ("01 - Tagged.mp3", tagged.read_bytes(), "audio/mpeg")]
    out = upload(env, files).json()
    did = out["draftId"]
    url = f"/api/admin/cards/drafts/{did}/separate"
    r = env.post(url, headers=ROOT())
    assert r.status_code == 201, r.text
    first, second = r.json()["drafts"]
    assert not (env.tmp / "card_drafts" / did).exists()
    one = env.get(f"/api/admin/cards/drafts/{first}", headers=ROOT()).json()
    two = env.get(f"/api/admin/cards/drafts/{second}", headers=ROOT()).json()
    assert [t["id"] for t in one["tracks"] + two["tracks"]] == [t["id"] for t in out["tracks"]]
    assert one["prefill"] == {"title": "The Real Title", "author": "Some Author", "description": "", "language": ""}
    assert one["cover"] == {"available": True, "source": "embedded", "from": None, "upload": False, "embedded": True, "ai": False} and two["cover"]["available"] is False
    assert two["prefill"]["title"] == "Plain" and two["prefill"]["author"] == ""
    listed = env.get("/api/admin/cards/drafts", headers=ROOT()).json()["drafts"]
    assert [(d["draftId"], d["title"]) for d in listed] == [(first, "The Real Title"), (second, "Plain")]
    assert env.get(f"/api/admin/cards/drafts/{second}/tracks/{two['tracks'][0]['id']}/audio", headers=ROOT()).status_code == 200
    assert env.post(url, headers=ROOT()).status_code == 404
    assert env.post(f"/api/admin/cards/drafts/{first}/separate", headers=ROOT()).status_code == 400


@needs_ffmpeg
def test_separate_is_all_or_nothing(env, monkeypatch):
    out = upload(env, [mp3(env, "a.mp3", 1), mp3(env, "b.mp3", 1)]).json()
    did = out["draftId"]
    url = f"/api/admin/cards/drafts/{did}/separate"
    folder = env.tmp / "card_drafts" / did
    before = sorted(p.name for p in folder.iterdir())
    (folder / "incoming-x.part").write_bytes(b"x")
    assert env.post(url, headers=ROOT()).status_code == 409
    (folder / "incoming-x.part").unlink()
    real, calls = os.replace, []

    def fail_second(src, dst):
        calls.append(1)
        if len(calls) == 2:
            raise OSError("disk")
        real(src, dst)

    monkeypatch.setattr(cards_create.os, "replace", fail_second)
    r = env.post(url, headers=ROOT())
    assert r.status_code == 500 and r.json()["detail"] == "Couldn't make separate cards"
    assert sorted(p.name for p in folder.iterdir()) == before
    assert [p.name for p in (env.tmp / "card_drafts").iterdir()] == [did]
    assert env.get(f"/api/admin/cards/drafts/{did}", headers=ROOT()).json() == out


# ---------------------------------------------------------------------------
# Copy-protected files and old drafts
# ---------------------------------------------------------------------------


def test_copy_protected_names_are_refused(env):
    for name in ("book.aax", "book.AAXC", "book.aa", "song.m4p"):
        r = upload(env, [(name, b"x", "audio/mp4")])
        assert r.status_code == 415, name
        assert r.json()["detail"] == f"{name} is copy-protected, so it can't be used. Use a copy without protection."


@needs_ffmpeg
def test_copy_protected_in_a_zip_or_by_codec(env, monkeypatch):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("book/song.m4p", b"x")
    r = upload(env, [("book.zip", buf.getvalue(), "application/zip")])
    assert r.status_code == 415 and r.json()["detail"].startswith("song.m4p is copy-protected")
    for tag in ("drms", "aavd", "enca"):
        streams = {"streams": [{"codec_type": "audio", "codec_tag_string": tag}], "format": {}}
        monkeypatch.setattr(audio_prep, "_run", lambda *a, s=streams, **k: json.dumps(s).encode())
        r = upload(env, [("locked.m4b", b"x", "audio/mp4")])
        assert r.status_code == 415 and r.json()["detail"].startswith("locked.m4b is copy-protected"), (tag, r.text)


@needs_ffmpeg
def test_old_drafts_and_old_clients(env):
    did, tid = one_track(env, 6, chapters=[("A", 0, 3), ("B", 3, 6)])
    path = env.tmp / "card_drafts" / did / "draft.json"
    meta = json.loads(path.read_text())
    del meta["prefill"]
    path.write_text(json.dumps(meta))
    view = env.get(f"/api/admin/cards/drafts/{did}", headers=ROOT()).json()
    assert view["prefill"] is None and view["tracks"][0]["splitMarks"] is False
    (row,) = env.get("/api/admin/cards/drafts", headers=ROOT()).json()["drafts"]
    assert row["title"] == view["tracks"][0]["title"]
    assert put_marks(env, did, tid).status_code == 200  # nothing to put back
    # An old client's body: no `split`, and keys the server does not know are ignored.
    r = env.post(f"/api/admin/cards/drafts/{did}/make", json=body([{"id": tid, "title": "", "other": 1}], splitChapters=True, new=2), headers=ROOT())
    assert r.status_code == 201, r.text
    job = wait(env, r.json()["jobId"])
    card = {c["slug"]: c for c in archives.build_library()}[job["results"][0]["slug"]]
    assert [t["title"] for t in card["tracks"]] == ["A", "B"]
