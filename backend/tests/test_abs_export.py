"""Export of Audiobookshelf cards as .7z archives that look like uploaded cards.

Audiobookshelf is mocked; the audio is made with ffmpeg when it is installed.
Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_abs_export.py
"""
import io
import json
import os
import re
import shutil
import subprocess
import time
from pathlib import Path

os.environ.setdefault("JWT_SECRET", "x" * 48)

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend.db import get_db
from backend import abs_cards, abs_export, abs_source_client, archives, db, routes_abs_export
from backend.tests.test_abs_cards import A, KEY, ROOT, URL, env as base_env, make, png  # noqa: F401

HAVE_FFMPEG = abs_export.ffmpeg_available()
needs_ffmpeg = pytest.mark.skipif(not HAVE_FFMPEG, reason="ffmpeg is not installed")


def make_audio(directory: Path, name: str, seconds: int) -> bytes:
    if not HAVE_FFMPEG:
        return b"not really audio " * 100
    out = directory / name
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"sine=frequency=440:duration={seconds}", str(out)],
        check=True, capture_output=True,
    )
    return out.read_bytes()


@pytest.fixture()
def audio(tmp_path_factory):
    d = tmp_path_factory.mktemp("audio")
    return {"book.m4a": make_audio(d, "book.m4a", 6), "part.mp3": make_audio(d, "part.mp3", 2)}


def item_json(item_id):
    if item_id == "li_chap":  # one aac file of 6 seconds, three chapters
        files = [{"index": 1, "ino": "501", "duration": 6.0, "mimeType": "audio/mp4", "metadata": {"filename": "book.m4b", "size": 1000}}]
        chapters = [{"id": i, "start": 2 * i, "end": 2 * i + 2, "title": f"Chapter {i + 1}"} for i in range(3)]
    elif item_id == "li_parts":  # three mp3 files
        files = [{"index": i, "ino": str(600 + i), "duration": 2.0, "mimeType": "audio/mpeg", "metadata": {"filename": f"0{i}_part.mp3", "size": 1000}} for i in (1, 2, 3)]
        chapters = []
    elif item_id == "li_dash":
        files = [{"index": 1, "ino": "601", "duration": 2.0, "mimeType": "audio/mpeg", "metadata": {"filename": "a.mp3", "size": 1000}}]
        chapters = []
    else:
        files = [{"index": 1, "ino": "999", "duration": 2.0, "mimeType": "audio/mpeg", "metadata": {"filename": "x.mp3", "size": 10}}]
        chapters = []
    return {
        "id": item_id,
        "media": {
            "duration": sum(f["duration"] for f in files),
            "metadata": {"title": "-Dragon" if item_id == "li_dash" else "A/B: The *Story*?", "authors": [{"id": "a", "name": "Ann Author"}], "genres": ["Stories"], "description": "<p>Line one.</p><p>Line two.</p>", "language": "en"},
            "chapters": chapters,
            "audioFiles": files,
        },
    }


@pytest.fixture()
def env(base_env, audio, tmp_path, monkeypatch):
    log = []

    def handle(request: httpx.Request) -> httpx.Response:
        log.append(request)
        if request.headers.get("authorization") != f"Bearer {KEY}":
            return httpx.Response(401)
        path = request.url.path
        m = re.fullmatch(r"/api/items/(li_\w+)", path)
        if m:
            return httpx.Response(200, json=item_json(m.group(1)))
        if re.fullmatch(r"/api/items/li_\w+/cover", path):
            return httpx.Response(200, content=png((400, 400)), headers={"content-type": "image/png"})
        m = re.fullmatch(r"/api/items/li_\w+/file/(\d+)", path)
        if m:
            ino = int(m.group(1))
            if ino == 501:
                data = audio["book.m4a"]
            elif ino == 999:
                return httpx.Response(500)
            else:
                data = audio["part.mp3"]
            return httpx.Response(200, stream=httpx.ByteStream(data), headers={"content-type": "application/octet-stream", "content-length": str(len(data))})
        return httpx.Response(404)

    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(handle))
    monkeypatch.setattr(abs_export, "EXPORT_DIR", tmp_path / "export")
    monkeypatch.setattr(archives, "AUDIO_TMP_DIR", tmp_path / "audio_tmp")
    abs_export.JOBS.clear()
    # The export routes live next to the card routes in the app the fixture built.
    app = FastAPI()
    app.include_router(routes_abs_export.router)
    from backend import routes_abs_cards, routes_library

    for r in (routes_abs_cards.router, routes_library.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.cache = base_env.cache
        c.log = log
        yield c
    abs_export.JOBS.clear()


def start(client, slug, mode, headers=None):
    return client.post(f"/api/admin/abs-cards/{slug}/export", json={"mode": mode}, headers=headers or ROOT())


def wait(client, job_id, until=("done", "error", "cancelled"), timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        body = client.get(f"/api/admin/abs-export/jobs/{job_id}", headers=ROOT()).json()
        if body["status"] in until:
            return body
        time.sleep(0.05)
    raise AssertionError(f"export did not finish: {body}")


def run_export(client, slug, mode):
    r = start(client, slug, mode)
    assert r.status_code == 202, r.text
    job = wait(client, r.json()["jobId"])
    assert job["status"] == "done", job
    dl = client.get(f"/api/admin/abs-export/jobs/{r.json()['jobId']}/download", headers=ROOT())
    assert dl.status_code == 200
    return r.json()["jobId"], job, dl


def unpack(data: bytes, dest: Path) -> Path:
    arc = dest / "in.7z"
    arc.write_bytes(data)
    out = dest / "out"
    out.mkdir()
    subprocess.run(["bsdtar", "-xf", str(arc), "-C", str(out)], check=True)
    (root,) = [p for p in out.iterdir() if p.is_dir()]
    return root


# --- names ----------------------------------------------------------------------------------------


def test_sanitize_and_file_name():
    assert abs_export.sanitize_name('A/B: The *Story*?') == "A B The Story"
    assert abs_export.sanitize_name("..hidden.. ") == "hidden"
    assert abs_export.sanitize_name("\x00\x1f", "x") == "x"
    assert "/" not in abs_export.sanitize_name("../../etc/passwd")
    from datetime import datetime

    assert abs_export.archive_file_name("stories", 'A/B: C', "absK3f9Q", datetime(2026, 12, 20)) == "stories - A B C[absK3f9Q] (2026-12-20).7z"
    assert abs_export.archive_file_name("", "T", "abs11111", datetime(2026, 1, 2)).startswith("audiobooks - T[abs11111] (2026-01-02)")


# --- files mode -----------------------------------------------------------------------------------


def test_files_mode_layout_and_formats(env, tmp_path):
    slug = make(env, item="li_parts")["slug"]
    jid, job, dl = run_export(env, slug, "files")
    assert job["progress"] == 1 and job["size"] == len(dl.content)
    assert job["fileName"].startswith("Stories - A B The Story[abs") and re.search(r" \(\d{4}-\d\d-\d\d\)\.7z$", job["fileName"])
    from urllib.parse import quote

    assert dl.headers["content-disposition"].startswith("attachment; filename")
    assert quote(job["fileName"], safe="") in dl.headers["content-disposition"] or job["fileName"] in dl.headers["content-disposition"]
    root = unpack(dl.content, tmp_path)
    assert root.name == "A B The Story"
    assert sorted(p.name for p in root.iterdir()) == ["audio_files", "card.txt", "images", "manifest.json", "playlist.json", "tracks.txt"]
    # Original files stay as they are, one track each.
    names = sorted(p.name for p in (root / "audio_files").iterdir())
    assert names == ["01 - Chapter 1.mp3", "02 - Chapter 2.mp3", "03 - Chapter 3.mp3"] or names == ["01 - 01 part.mp3", "02 - 02 part.mp3", "03 - 03 part.mp3"]
    assert (root / "images" / "cover_image.png").read_bytes()[:8] == b"\x89PNG\r\n\x1a\n"

    card_txt = (root / "card.txt").read_text()
    keys = [line.split("::")[0] for line in card_txt.splitlines()]
    assert keys == ["Title", "Author", "CardID", "Category", "Description", "Languages", "Version", "CreatedAt", "UpdatedAt"]
    assert "Description:: Line one. Line two." in card_txt and re.search(r"CardID:: abs\w{5}", card_txt)
    assert re.search(r"CreatedAt:: \d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z", card_txt)
    tracks_txt = (root / "tracks.txt").read_text()
    assert re.fullmatch(r"(TrackNumber:: \d+\nTitle:: .+\nDuration:: \d+\.\d{6}\n\n?)+", tracks_txt)
    playlist = json.loads((root / "playlist.json").read_text())
    assert list(playlist) == ["cardId", "title", "metadata", "content"] and playlist["content"] == {"chapters": []}
    manifest = json.loads((root / "manifest.json").read_text())
    assert list(manifest)[:2] == ["version", "cardId"] and manifest["version"] == 1
    import hashlib

    for rel, meta in manifest["files"].items():
        data = (root / rel).read_bytes()
        assert meta == {"sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data)}
    assert "manifest.json" not in manifest["files"] and "images/cover_image.png" in manifest["files"] and "card.txt" in manifest["files"]


def test_exported_archive_imports_back(env, tmp_path, monkeypatch):
    slug = make(env, item="li_parts")["slug"]
    _jid, job, dl = run_export(env, slug, "files")
    arc_dir = tmp_path / "archives"
    arc_dir.mkdir(exist_ok=True)
    path = arc_dir / job["fileName"]
    path.write_bytes(dl.content)
    monkeypatch.setattr(archives, "ARCHIVES_DIR", arc_dir)
    card = archives.index_single_archive(path)
    assert card["card"]["Title"] == "A/B: The *Story*?"
    assert card["card"]["CardID"].startswith("abs") and card["card"]["Author"] == "Ann Author"
    assert [t["num"] for t in card["tracks"]] == [1, 2, 3]
    assert [t["title"] for t in card["tracks"]] == ["01 part", "02 part", "03 part"]
    assert all(t["audioMember"] and t["audioMember"].endswith(".mp3") for t in card["tracks"])
    # Non-m4a files get their size and hash from the manifest too.
    assert all(t["bytes"] and len(t["sha256"]) == 64 for t in card["tracks"])
    assert card["coverUrl"] and card["coverUrl"].endswith("cover_image.png")
    found = archives.get_card_by_slug(card["slug"])
    assert found
    if shutil.which("7z"):  # the server unpacks audio with 7z (this Mac may only have bsdtar)
        got = archives.ensure_audio_extracted(card["slug"], 2, prefetch=False)
        assert got and got[2].stat().st_size > 0


@needs_ffmpeg
def test_files_mode_keeps_original_bytes(env, tmp_path, audio):
    slug = make(env, item="li_parts")["slug"]
    _jid, _job, dl = run_export(env, slug, "files")
    root = unpack(dl.content, tmp_path)
    assert all(p.read_bytes() == audio["part.mp3"] for p in (root / "audio_files").iterdir())


# --- tracks mode ----------------------------------------------------------------------------------


@needs_ffmpeg
def test_tracks_mode_splits_chapters(env, tmp_path):
    slug = make(env, item="li_chap")["slug"]
    _jid, job, dl = run_export(env, slug, "tracks")
    root = unpack(dl.content, tmp_path)
    names = sorted(p.name for p in (root / "audio_files").iterdir())
    assert names == ["01 - Chapter 1.m4a", "02 - Chapter 2.m4a", "03 - Chapter 3.m4a"]
    tracks = archives.parse_tracks((root / "tracks.txt").read_text())
    assert [t["title"] for t in tracks] == ["Chapter 1", "Chapter 2", "Chapter 3"]
    for t, p in zip(tracks, sorted((root / "audio_files").iterdir())):
        assert abs(t["duration"] - abs_export.probe(p)["duration"]) < 0.01
        assert 1.5 < t["duration"] < 2.6
        assert abs_export.probe(p)["codec"] == "aac"


@needs_ffmpeg
def test_tracks_mode_converts_mp3_to_m4a(env, tmp_path):
    slug = make(env, item="li_parts")["slug"]
    _jid, _job, dl = run_export(env, slug, "tracks")
    root = unpack(dl.content, tmp_path)
    files = sorted((root / "audio_files").iterdir())
    assert [p.suffix for p in files] == [".m4a"] * 3
    assert all(abs_export.probe(p)["codec"] == "aac" for p in files)


# --- safety and control ---------------------------------------------------------------------------


@needs_ffmpeg
def test_key_never_in_outputs(env, tmp_path, capfd):
    slug = make(env, item="li_chap")["slug"]
    jid, job, dl = run_export(env, slug, "tracks")
    assert KEY not in json.dumps(job) and KEY.encode() not in dl.content
    root = unpack(dl.content, tmp_path)
    for p in root.rglob("*"):
        if p.is_file():
            assert KEY.encode() not in p.read_bytes()
    assert URL.encode() not in (root / "card.txt").read_bytes()
    # A failing download reports without the key or the address.
    bad = make(env, item="li_bad")["slug"]
    r = start(env, bad, "files")
    failed = wait(env, r.json()["jobId"])
    assert failed["status"] == "error" and failed["error"]
    text = json.dumps(failed) + capfd.readouterr().out + capfd.readouterr().err
    assert KEY not in text and URL not in text
    assert not (abs_export.EXPORT_DIR / r.json()["jobId"]).exists()


def test_non_admin_is_refused(env):
    slug = make(env, item="li_parts")["slug"]
    assert start(env, slug, "files", A()).status_code == 403
    assert env.get("/api/admin/abs-export/jobs/x", headers=A()).status_code == 403
    assert env.get(f"/api/admin/abs-cards/{slug}/export", headers=A()).status_code == 403
    assert env.post("/api/admin/abs-export/jobs/x/cancel", headers=A()).status_code == 403
    assert env.get("/api/admin/abs-export/jobs/x/download", headers=A()).status_code == 403
    assert env.post(f"/api/admin/abs-cards/{slug}/export", json={"mode": "files"}).status_code in (401, 403)


def test_bad_requests(env):
    slug = make(env, item="li_parts")["slug"]
    assert start(env, slug, "zip").status_code == 422
    assert start(env, "abs-nope", "files").status_code == 404
    assert env.get("/api/admin/abs-export/jobs/nope", headers=ROOT()).status_code == 404
    jid = start(env, slug, "files").json()["jobId"]
    wait(env, jid)
    other = env.get("/api/admin/abs-export/jobs/nope/download", headers=ROOT())
    assert other.status_code == 404


def _slow_download(started):
    def slow(job, source, item_id, stored, dest, base, span, label):
        started.set()
        while True:
            abs_export._check(job)
            time.sleep(0.02)

    return slow


def test_cancel_cleans_up_and_one_job_per_card(env, monkeypatch):
    import threading

    started = threading.Event()
    monkeypatch.setattr(abs_export, "_download", _slow_download(started))
    slug = make(env, item="li_parts")["slug"]
    r = start(env, slug, "files")
    jid = r.json()["jobId"]
    assert started.wait(5)
    assert env.get(f"/api/admin/abs-export/jobs/{jid}", headers=ROOT()).json()["status"] == "running"
    assert start(env, slug, "files").status_code == 409
    assert env.get(f"/api/admin/abs-export/jobs/{jid}/download", headers=ROOT()).status_code == 409
    assert env.post(f"/api/admin/abs-export/jobs/{jid}/cancel", headers=ROOT()).status_code == 200
    assert wait(env, jid)["status"] == "cancelled"
    assert not (abs_export.EXPORT_DIR / jid).exists()
    # Cancelled: the card can be exported again.
    monkeypatch.undo()


def test_new_export_replaces_the_old_one_and_expiry(env, monkeypatch):
    slug = make(env, item="li_parts")["slug"]
    first, job, _dl = run_export(env, slug, "files")
    assert (abs_export.EXPORT_DIR / first).is_dir()
    second, _job, _dl = run_export(env, slug, "files")
    assert not (abs_export.EXPORT_DIR / first).exists() and (abs_export.EXPORT_DIR / second).is_dir()
    assert env.get(f"/api/admin/abs-export/jobs/{first}", headers=ROOT()).status_code == 404
    abs_export.JOBS[second].finished_at = time.time() - 25 * 3600
    assert env.get(f"/api/admin/abs-export/jobs/{second}", headers=ROOT()).status_code == 404
    assert not (abs_export.EXPORT_DIR / second).exists()


def test_latest_export_for_a_card_can_be_picked_up_again(env):
    slug = make(env, item="li_parts")["slug"]
    assert env.get(f"/api/admin/abs-cards/{slug}/export", headers=ROOT()).status_code == 404
    job_id, job, _dl = run_export(env, slug, "files")
    got = env.get(f"/api/admin/abs-cards/{slug}/export", headers=ROOT())
    assert got.status_code == 200
    assert got.json()["jobId"] == job_id and got.json()["status"] == "done" and got.json()["fileName"]
    abs_export.JOBS[job_id].finished_at = time.time() - 25 * 3600
    assert env.get(f"/api/admin/abs-cards/{slug}/export", headers=ROOT()).status_code == 404


def test_orphan_folders_are_removed(env):
    (abs_export.EXPORT_DIR / "leftover").mkdir(parents=True)
    abs_export.cleanup()
    assert not (abs_export.EXPORT_DIR / "leftover").exists()


def test_disk_space_checked_before_starting(env, monkeypatch):
    slug = make(env, item="li_parts")["slug"]
    monkeypatch.setattr(abs_export.shutil, "disk_usage", lambda _p: shutil._ntuple_diskusage(100, 100, 0))
    r = start(env, slug, "files")
    assert r.status_code == 507 and "disk" in r.json()["detail"]
    assert not abs_export.JOBS


def test_tracks_mode_needs_ffmpeg(env, monkeypatch):
    slug = make(env, item="li_parts")["slug"]
    monkeypatch.setattr(abs_export, "ffmpeg_available", lambda: False)
    assert start(env, slug, "tracks").status_code == 503


def _set_icons(slug, nums):
    from backend import icon_store

    icon_id = icon_store.store_png(png((16, 16)))
    with get_db() as conn:
        for n in nums:
            abs_cards.set_track_icon(conn, slug, n, icon_id)


def test_files_mode_icons_when_counts_match(env, tmp_path):
    slug = make(env, item="li_parts")["slug"]
    _set_icons(slug, [2])
    _jid, _job, dl = run_export(env, slug, "files")
    root = unpack(dl.content, tmp_path)
    assert sorted(p.name for p in (root / "images").iterdir()) == ["1.png", "2.png", "3.png", "cover_image.png"]  # 1 and 3 are the default number icons
    assert open(root / "images" / "2.png", "rb").read() != open(root / "images" / "1.png", "rb").read()
    assert "images/2.png" in json.loads((root / "manifest.json").read_text())["files"]


def test_chapter_card_icons_by_mode(env, tmp_path):
    slug = make(env, item="li_chap")["slug"]
    _set_icons(slug, [3])
    # Files mode: one file but three displayed chapter tracks, so the chosen icons do not apply: only the file's number icon.
    _jid, _job, dl = run_export(env, slug, "files")
    (tmp_path / "f").mkdir()
    root = unpack(dl.content, tmp_path / "f")
    assert sorted(p.name for p in (root / "images").iterdir()) == ["1.png", "cover_image.png"]
    if HAVE_FFMPEG:
        _jid, _job, dl = run_export(env, slug, "tracks")
        (tmp_path / "t").mkdir()
        root = unpack(dl.content, tmp_path / "t")
        assert sorted(p.name for p in (root / "images").iterdir()) == ["1.png", "2.png", "3.png", "cover_image.png"]


# --- archive file formats -------------------------------------------------------------------------


def test_exported_archive_formats(env, tmp_path):
    slug = make(env, item="li_parts")["slug"]
    _jid, _job, dl = run_export(env, slug, "files")
    root = unpack(dl.content, tmp_path)
    key_order = lambda text: [l.split("::")[0] for l in text.splitlines() if "::" in l]  # noqa: E731
    assert key_order((root / "card.txt").read_text())[:4] == ["Title", "Author", "CardID", "Category"]
    assert key_order((root / "tracks.txt").read_text())[:3] == ["TrackNumber", "Title", "Duration"]
    manifest = json.loads((root / "manifest.json").read_text())
    assert "files" in manifest and set(next(iter(manifest["files"].values()))) >= {"sha256", "bytes"}
    playlist = json.loads((root / "playlist.json").read_text())
    assert {"title", "metadata", "content"} <= set(playlist)
    assert (root / "tracks.txt").read_text().startswith("TrackNumber:: 1\nTitle:: ")


def test_title_starting_with_a_dash_is_not_an_option(env, tmp_path):
    slug = make(env, item="li_dash")["slug"]
    _jid, job, dl = run_export(env, slug, "files")
    root = unpack(dl.content, tmp_path)
    assert root.name == "Dragon" and (root / "card.txt").read_text().startswith("Title:: -Dragon")


def test_a_broken_cover_only_skips_the_cover(env, tmp_path, monkeypatch):
    from PIL import Image

    def bomb(*_a, **_k):
        raise Image.DecompressionBombError("too big")

    monkeypatch.setattr(abs_export.Image, "open", bomb)
    slug = make(env, item="li_parts")["slug"]
    _jid, _job, dl = run_export(env, slug, "files")
    root = unpack(dl.content, tmp_path)
    assert not (root / "images" / "cover_image.png").exists() and (root / "images" / "1.png").exists()
