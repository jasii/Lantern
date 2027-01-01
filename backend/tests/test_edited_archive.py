"""Downloading a card with the edits made in Lantern, and audio files numbered 01, 02. The card archives are written by hand
(the "audio" is just bytes: nothing here plays it).

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_edited_archive.py
"""
import io
import json
import os
import subprocess
import time

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from PIL import Image

from backend import abs_export, archives, card_overrides, edited_archive, icon_store, routes_auth, routes_edited_archive
from backend.db import get_db, set_setting
from backend.tests import test_abs_cards
from backend.tests.test_abs_cards import A, B, ROOT, library, make, png

CARD_TXT = ("Title:: The Old Title\nAuthor:: Old Author\nCardID:: abcde\nCategory:: stories\nSomething:: kept as it is\n"
            "Description:: Old words.\nVersion:: 1\n")


@pytest.fixture()
def env(tmp_path, monkeypatch):
    fixture = test_abs_cards.env.__wrapped__(tmp_path, monkeypatch)
    c = next(fixture)
    c.app.include_router(routes_edited_archive.router)
    c.app.include_router(routes_auth.router)
    c.tmp = tmp_path
    (tmp_path / "archives").mkdir()
    edited_archive.cleanup_all()
    with get_db() as db:
        set_setting(db, "allow_downloads", "1")
    yield c
    edited_archive.cleanup_all()
    next(fixture, None)


def picture(colour):
    out = io.BytesIO()
    Image.new("RGB", (16, 16), colour).save(out, "PNG")
    return out.getvalue()


def pack(env, files, name="stories - Old[abcde] (2024-01-01).7z", top="The Card"):
    """Writes an archive of {path: text or bytes} under one top folder and returns its path.

    The files are listed in the order given: left to the disk, the order differs between machines, and it decides which of two
    files with the same track number is the track's."""
    root = env.tmp / "source" / name / top
    for rel, data in files.items():
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data.encode() if isinstance(data, str) else data)
    out = env.tmp / "archives" / name
    subprocess.run(["bsdtar", "--format", "7zip", "-cf", str(out), "-C", str(root.parent), "--", *(f"{top}/{rel}" for rel in files)], check=True)
    return out


def usual(count=3, ext=".m4a", card_txt=CARD_TXT, names=None):
    names = names or [f"Part {n}" for n in range(1, count + 1)]
    files = {
        "card.txt": card_txt,
        "tracks.txt": abs_export.tracks_txt([(n, name, float(n)) for n, name in enumerate(names, 1)]),
        "playlist.json": json.dumps({"cardId": "abcde", "title": "The Old Title", "metadata": {"author": "Old Author", "other": 1}}),
        "manifest.json": json.dumps({"version": 1, "cardId": "abcde", "extra": "stays", "files": {}}),
        "images/cover_image.png": picture((1, 1, 1)),
    }
    for n, name in enumerate(names, 1):
        files[f"audio_files/{n} - {name}{ext}"] = f"audio {n}".encode()
        files[f"images/{n}.png"] = picture((n % 250, 2, 2))
    return files


def card_of(env):
    (card,) = [c for c in archives.build_library() if c.get("source") != "audiobookshelf"]
    return card


def shown(env, slug, headers=None):
    return env.get(f"/api/cards/{slug}", headers=headers or ROOT()).json()["card"]


def edit(slug, fields=None, titles=None, icons=None, art=None):
    with get_db() as db:
        if fields:
            card_overrides.set_overrides(db, slug, fields)
        if titles:
            card_overrides.set_track_titles(db, slug, titles)
        for num, colour in (icons or {}).items():
            card_overrides.set_track_icon(db, slug, num, icon_store.store_png(picture(colour)))
        if art:
            out = io.BytesIO()
            Image.new("RGB", (64, 100), art).save(out, "JPEG")
            card_overrides.set_art(db, slug, out.getvalue())


def start(env, slug, headers=None):
    return env.post(f"/api/cards/{slug}/edited-archive", json={}, headers=headers or ROOT())


def wait(env, job_id, headers=None):
    end = time.time() + 30
    while time.time() < end:
        job = env.get(f"/api/edited-archives/{job_id}", headers=headers or ROOT()).json()
        if job["status"] not in ("queued", "running"):
            return job
        time.sleep(0.05)
    raise AssertionError("job did not finish")


def copy(env, slug):
    """Makes and downloads a copy, checks its checksums and that the stored file is as it was, then indexes it.
    Returns (card, {path under the card folder: bytes}, response)."""
    stored = archives.ARCHIVES_DIR / archives.get_card_by_slug(slug)["archiveName"]
    before = (stored.read_bytes(), stored.stat().st_mtime_ns, sorted(p.name for p in archives.ARCHIVES_DIR.iterdir()))
    r = start(env, slug)
    assert r.status_code == 200, r.text
    job = wait(env, r.json()["jobId"])
    assert job["status"] == "done", job
    got = env.get(f"/api/edited-archives/{job['jobId']}/download", headers=ROOT())
    assert got.status_code == 200 and len(got.content) == job["size"]
    assert (stored.read_bytes(), stored.stat().st_mtime_ns, sorted(p.name for p in archives.ARCHIVES_DIR.iterdir())) == before

    place = env.tmp / f"copy-{job['jobId']}"
    place.mkdir()
    # Not the stored name: the index would take it for the stored card.
    packed = place / f"copy {job['fileName']}"
    packed.write_bytes(got.content)
    subprocess.run(["bsdtar", "-xf", str(packed), "-C", str(place / ".")], check=True)
    (root,) = [p for p in place.iterdir() if p.is_dir()]
    files = {p.relative_to(root).as_posix(): p.read_bytes() for p in root.rglob("*") if p.is_file()}
    listed = json.loads(files["manifest.json"])["files"]
    assert set(listed) == set(files) - {"manifest.json"}
    assert all(listed[name] == abs_export._sha(root / name) for name in listed)
    card = archives.index_single_archive(packed)
    return card, files, got


def audio_of(files):
    return {name.removeprefix("audio_files/"): data for name, data in files.items() if name.startswith("audio_files/")}


def test_track_numbers_are_padded():
    assert [abs_export.track_number(n, 12) for n in (1, 12)] == ["01", "12"]
    assert [abs_export.track_number(n, 100) for n in (1, 99, 100)] == ["001", "099", "100"]


@pytest.mark.parametrize("ext", [".mp3", ".m4a"])
def test_the_copy_has_the_edits_and_keeps_the_rest(env, ext):
    stored = pack(env, usual(ext=ext))
    slug = card_of(env)["slug"]
    edit(slug, fields={"title": "New Title", "age": "3-5", "description": "Line one.\nLine two."},
         titles={2: "A/B: what? [new]"}, icons={3: (9, 200, 9)}, art=(200, 9, 9))
    card, files, got = copy(env, slug)

    assert card["card"]["Title"] == "New Title" and card["card"]["Author"] == "Old Author"
    assert card["card"]["AgeRange"] == "3-5" and card["card"]["Description"] == "Line one. Line two."
    text = files["card.txt"].decode()
    assert text == ("Title:: New Title\nAuthor:: Old Author\nCardID:: abcde\nCategory:: stories\nSomething:: kept as it is\n"
                    "Description:: Line one. Line two.\nVersion:: 1\nAgeRange:: 3-5\n")
    assert [(t["title"], t["duration"]) for t in card["tracks"]] == [("Part 1", 1.0), ("A/B: what? [new]", 2.0), ("Part 3", 3.0)]
    assert audio_of(files) == {f"01 - Part 1{ext}": b"audio 1", f"02 - A B what [new]{ext}": b"audio 2", f"03 - Part 3{ext}": b"audio 3"}
    assert [t["audioMember"].rsplit("/", 1)[1][:2] for t in card["tracks"]] == ["01", "02", "03"]
    assert files["images/1.png"] == picture((1, 2, 2)) and files["images/3.png"] == picture((9, 200, 9))
    assert card["coverUrl"].endswith("cover_image.jpg") and "images/cover_image.png" not in files
    playlist = json.loads(files["playlist.json"])
    assert playlist["title"] == "New Title" and playlist["metadata"] == {"author": "Old Author", "other": 1}
    assert json.loads(files["manifest.json"])["extra"] == "stays"

    disposition = got.headers["content-disposition"]
    assert "New%20Title%5Babcde%5D" in disposition or "New Title[abcde]" in disposition
    with get_db() as db:
        row = db.execute("SELECT * FROM activity_logs WHERE event_type = 'download_7z'").fetchone()
    assert row["card_slug"] == slug and json.loads(row["details_json"])["edited"] is True
    assert stored.is_file()


@pytest.mark.parametrize("count", [11, 101])
def test_files_sort_in_track_order_and_tracks_may_swap_titles(env, count):
    pack(env, usual(count))
    slug = card_of(env)["slug"]
    edit(slug, titles={1: "Part 2", 2: "Part 1"})
    card, files, _got = copy(env, slug)
    names = sorted(audio_of(files))
    assert [audio_of(files)[n] for n in names] == [f"audio {n}".encode() for n in range(1, count + 1)]
    width = 3 if count >= 100 else 2
    assert names[0] == f"{1:0{width}d} - Part 2.m4a" and names[1] == f"{2:0{width}d} - Part 1.m4a"
    assert [t["audioMember"].rsplit("/", 1)[1] for t in card["tracks"]] == names


def test_a_card_without_tracks_txt_updates_its_restoration_map(env):
    paths = ["audio_files/aaa.m4a", "audio_files/b[1]*.m4a"]
    pack(env, {
        "card.txt": "Title:: Mapped\nCardID:: abcde\n",
        paths[0]: b"first", paths[1]: b"second",
        "playlist.json": json.dumps({"content": {"chapters": [{"tracks": [{"title": "Alpha", "duration": 4}, {"title": "Beta", "duration": 5}]}]}}),
        "restoration-map.json": json.dumps({"audio": [
            {"path": p, "chapterIndex": 0, "trackIndex": i} for i, p in enumerate(paths)
        ] + [{"path": "../../outside", "chapterIndex": 9, "trackIndex": 0}]}),
    })
    slug = card_of(env)["slug"]
    edit(slug, titles={1: "../../etc"})
    card, files, _got = copy(env, slug)
    assert audio_of(files) == {"01 - etc.m4a": b"first", "02 - Beta.m4a": b"second"}
    assert [e["path"] for e in json.loads(files["restoration-map.json"])["audio"]] == [
        "audio_files/01 - etc.m4a", "audio_files/02 - Beta.m4a", "../../outside"]
    assert [(t["title"], t["duration"]) for t in card["tracks"]] == [("../../etc", 4.0), ("Beta", 5.0)]


def test_tracks_that_share_a_file_or_have_none_and_files_of_no_track(env):
    files = usual(1)
    files["tracks.txt"] = abs_export.tracks_txt([(1, "Part 1", 1), (2, "Gone", 1), (3, "Three", 1)])
    files["audio_files/3 - Three.m4a"] = b"three"
    files["audio_files/01 - Part 1.m4a"] = b"in the way"  # a file of no track, with the name the copy wants
    files["audio_files/extra.m4a"] = b"extra"
    pack(env, files)
    card = card_of(env)
    assert card["tracks"][1]["audioMember"] is None
    edit(card["slug"], fields={"title": "Shared"})
    _card, out, _got = copy(env, card["slug"])
    assert audio_of(out) == {"01 - Part 1.m4a": b"in the way", "01 - Part 1 (2).m4a": b"audio 1", "03 - Three.m4a": b"three",
                             "extra.m4a": b"extra"}

    shared = {**card, "tracks": [card["tracks"][0], {**card["tracks"][0], "num": 2, "title": "Again"}]}
    job = edited_archive.Job(card["slug"], "root")
    out_path = edited_archive.build(job, {"card": shared, "edits": {}, "cover": None, "icons": {}})
    listing = subprocess.run(["bsdtar", "-tf", str(out_path)], capture_output=True, text=True, check=True).stdout
    assert "02 - Again.m4a" in listing and "01 - Part 1 (2).m4a" in listing


def test_a_card_without_card_txt_gets_one(env):
    files = usual(1)
    del files["card.txt"]
    pack(env, files)
    slug = card_of(env)["slug"]
    edit(slug, fields={"author": "Somebody"})
    card, out, _got = copy(env, slug)
    assert "Author:: Somebody\n" in out["card.txt"].decode() and card["card"]["Author"] == "Somebody"


def test_has_edits_only_when_something_shows(env):
    pack(env, usual(2))
    slug = card_of(env)["slug"]

    def flags():
        listed = [c for c in library(env, ROOT()) if c["slug"] == slug][0]
        assert listed.get("hasEdits", False) == shown(env, slug).get("hasEdits", False)
        return listed.get("hasEdits", False)

    assert flags() is False
    edit(slug, fields={"title": "The Old Title"}, titles={1: "Part 1", 9: "No such track"})
    assert flags() is False
    for change in ({"fields": {"title": "Other"}}, {"titles": {2: "Other"}}, {"icons": {1: (5, 5, 5)}}, {"art": (5, 5, 5)}):
        edit(slug, **change)
        assert flags() is True, change
        with get_db() as db:
            card_overrides.set_overrides(db, slug, {"title": ""})
            card_overrides.set_track_titles(db, slug, {1: "", 2: "", 9: ""})
            card_overrides.set_track_icon(db, slug, 1, None)
            card_overrides.clear_art(db, slug)
        assert flags() is False, change


def test_audiobookshelf_cards_have_no_edits_and_no_copy(env):
    slug = make(env)["slug"]
    r = env.put(f"/api/admin/cards/{slug}/tracks/titles", json={"titles": {"1": "Other"}}, headers=ROOT())
    assert r.status_code in (200, 404)
    with get_db() as db:
        card_overrides.set_track_titles(db, slug, {1: "Other"})
    assert "hasEdits" not in shown(env, slug)
    assert start(env, slug).status_code == 404


def test_who_may_download(env, monkeypatch):
    pack(env, usual(1))
    slug = card_of(env)["slug"]
    assert start(env, "no-such-card").status_code == 404
    assert start(env, slug, B()).status_code == 404  # another household
    mine = start(env, slug).json()["jobId"]
    wait(env, mine)
    for headers in (A(), B()):  # another user's job
        assert env.get(f"/api/edited-archives/{mine}", headers=headers).status_code == 404
        assert env.get(f"/api/edited-archives/{mine}/download", headers=headers).status_code == 404
        assert env.post(f"/api/edited-archives/{mine}/cancel", headers=headers).status_code == 404

    # The card is taken from the household after the copy was made.
    theirs = start(env, slug, A()).json()["jobId"]
    wait(env, theirs, A())
    with get_db() as db:
        db.execute("DELETE FROM household_card_shares")
    assert env.get(f"/api/edited-archives/{theirs}/download", headers=A()).status_code == 404

    with get_db() as db:
        set_setting(db, "allow_downloads", "0")
    for r in (start(env, slug), env.get(f"/api/edited-archives/{mine}", headers=ROOT()),
              env.get(f"/api/edited-archives/{mine}/download", headers=ROOT()),
              env.post(f"/api/edited-archives/{mine}/cancel", headers=ROOT())):
        assert (r.status_code, r.json()["detail"]) == (403, "Downloads are turned off")
    with get_db() as db:
        set_setting(db, "allow_downloads", "1")

    locked = ROOT()
    monkeypatch.setattr(routes_auth, "_can_lock", lambda user: True)
    assert env.post("/api/auth/lock", headers=locked).status_code == 200
    for r in (start(env, slug, locked), env.get(f"/api/edited-archives/{mine}", headers=locked),
              env.get(f"/api/edited-archives/{mine}/download", headers=locked)):
        assert (r.status_code, r.json()["detail"]) == (403, "Parent lock is on")


def test_not_enough_space(env, monkeypatch):
    pack(env, usual(1))
    slug = card_of(env)["slug"]
    monkeypatch.setattr(edited_archive, "MARGIN_BYTES", 10 ** 18)
    assert start(env, slug).status_code == 507


def test_cancel_a_waiting_job_and_a_new_one_replaces_the_old(env, monkeypatch):
    pack(env, usual(1))
    slug = card_of(env)["slug"]
    for _ in range(edited_archive.MAX_RUNNING):  # both places are taken, so the job waits
        assert edited_archive._slots.acquire(timeout=10)
    try:
        jid = start(env, slug).json()["jobId"]
        url = f"/api/edited-archives/{jid}"
        assert env.get(url, headers=ROOT()).json()["status"] == "queued"
        assert env.get(f"{url}/download", headers=ROOT()).status_code == 409
        assert env.post(f"{url}/cancel", headers=ROOT()).json()["status"] == "cancelled"
    finally:
        for _ in range(edited_archive.MAX_RUNNING):
            edited_archive._slots.release()

    done = start(env, slug).json()["jobId"]
    assert env.get(url, headers=ROOT()).status_code == 404  # the earlier job is gone
    assert wait(env, done)["status"] == "done"
    assert (edited_archive.folder() / done).is_dir()
    assert env.post(f"/api/edited-archives/{done}/cancel", headers=ROOT()).json()["status"] == "cancelled"
    assert not (edited_archive.folder() / done).exists()
    assert env.get(f"/api/edited-archives/{done}/download", headers=ROOT()).status_code == 409


def test_cancel_while_unpacking_deletes_the_work(env, monkeypatch):
    pack(env, usual(1))
    slug = card_of(env)["slug"]
    real = edited_archive._unpack

    def slow(job, archive, into):
        real(job, archive, into)
        job.cancel.wait(10)

    monkeypatch.setattr(edited_archive, "_unpack", slow)
    jid = start(env, slug).json()["jobId"]
    job = edited_archive.JOBS[jid]
    while job.status != "running":
        time.sleep(0.01)
    env.post(f"/api/edited-archives/{jid}/cancel", headers=ROOT())
    end = time.time() + 10
    while (edited_archive.folder() / jid).exists() and time.time() < end:
        time.sleep(0.02)
    assert job.status == "cancelled" and not (edited_archive.folder() / jid).exists()


def test_a_changed_archive_or_a_broken_one_fails(env, monkeypatch):
    stored = pack(env, usual(1))
    slug = card_of(env)["slug"]
    real = edited_archive._unpack

    def touch(job, archive, into):
        real(job, archive, into)
        os.utime(archive, ns=(1, 1))

    monkeypatch.setattr(edited_archive, "_unpack", touch)
    job = wait(env, start(env, slug).json()["jobId"])
    assert (job["status"], job["error"]) == ("error", edited_archive.CHANGED)
    assert not (edited_archive.folder() / job["jobId"]).exists() and stored.is_file()


def test_a_finished_copy_expires_and_startup_empties_the_folder(env, monkeypatch):
    pack(env, usual(1))
    slug = card_of(env)["slug"]
    monkeypatch.setattr(edited_archive, "KEEP_SECONDS", 0.5)
    jid = start(env, slug).json()["jobId"]
    end = time.time() + 30
    while (jid in edited_archive.JOBS) and time.time() < end:
        time.sleep(0.05)  # nobody asks: the timer deletes it by itself
    assert jid not in edited_archive.JOBS and not (edited_archive.folder() / jid).exists()
    assert env.get(f"/api/edited-archives/{jid}", headers=ROOT()).status_code == 404

    left = edited_archive.folder() / "from-before-a-restart"
    left.mkdir(parents=True)
    edited_archive.cleanup_all()
    assert not edited_archive.folder().exists()
