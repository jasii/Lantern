"""Cards a family adds: who may, what waits for the server admin, listening, deciding and cleanup.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_submissions.py
"""
import io
import json
import os
import threading
import time
import zipfile

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_cards, abs_import, archives, audio_prep, cards_create, db, original_cards, ratelimit, sources, submissions
from backend import routes_abs_import, routes_auth, routes_cards_create, routes_library, routes_original_cards
from backend import routes_households, routes_sharing, routes_submissions
from backend.db import get_db, hash_secret
from backend.tests.test_abs_cards import bearer
from backend.tests.test_cards_create import body, make_audio, needs_ffmpeg
from backend.tests.test_original_cards import CARD, LINK, PAGE, SIG, MEDIA_SIG, good_routes, page, serve

ADMIN = lambda: bearer("root", "hR", "admin")  # noqa: E731
PA = lambda: bearer("pa", "hA")  # noqa: E731
PA2 = lambda: bearer("pa2", "hA")  # noqa: E731
PB = lambda: bearer("pb", "hB")  # noqa: E731
KID = lambda: bearer("kid", "hA")  # noqa: E731
QUEUE_TOKEN = "yt_queue_token"


@pytest.fixture()
def env(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    cache = tmp_path / "cache"
    cache.mkdir()
    for mod in (archives, abs_cards, routes_library):
        monkeypatch.setattr(mod, "CACHE_DIR", cache)
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "archives")
    monkeypatch.setattr(archives, "AUDIO_TMP_DIR", cache / "audio_tmp")
    monkeypatch.setattr(original_cards, "RETRY_DELAY", 0)
    ratelimit._attempts.clear()
    abs_cards._last_cards = []
    abs_import._cancelled.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        people = (("root", "admin", 1), ("pa", "parent", 0), ("pa2", "parent", 0), ("pb", "parent", 0), ("kid", "kid", 0))
        for uid, role, admin in people:
            conn.execute(
                "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
                (uid, uid, hash_secret("pw"), role, admin),
            )
        for hid, owner in (("hR", "root"), ("hA", "pa"), ("hB", "pb")):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at, auto_new_cards) VALUES (?, ?, ?, 0, 0)", (hid, hid, owner))
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'owner', 0)", (hid, owner))
        for uid, role in (("pa2", "parent"), ("kid", "kid")):
            conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hA', ?, ?, 0)", (uid, role))
        conn.execute("UPDATE users SET parent_pin_hash = ?", (hash_secret("1234"),))
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")

    async def public(host):
        return True

    monkeypatch.setattr(sources, "resolves_public", public)
    app = FastAPI()
    for r in (routes_auth.router, routes_cards_create.router, routes_original_cards.router, routes_abs_import.router,
              routes_library.router, routes_sharing.router, routes_households.router, routes_submissions.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.tmp = tmp_path
        c.monkeypatch = monkeypatch
        c.calls = []
        yield c


def mode(household, value):
    with get_db() as conn:
        conn.execute("UPDATE households SET add_cards = ? WHERE id = ?", (value, household))


def shared(household):
    with get_db() as conn:
        return sorted(r[0] for r in conn.execute("SELECT card_slug FROM household_card_shares WHERE household_id = ?", (household,)))


def library_slugs():
    return [c["slug"] for c in archives.build_library()]


def waiting_files(env):
    return sorted(p.name for p in (env.tmp / "card_submissions").glob("*") if p.is_file())


def make_draft(env, headers, name="01 - Song.mp3", seconds=3):
    data = make_audio(env.tmp / f"src-{name}", seconds, "mp3")
    return env.post("/api/admin/cards/drafts", files=[("files", (name, data, "audio/mpeg"))], headers=headers)


def start_make(env, headers, draft, title="My Story"):
    tracks = [{"id": t["id"], "title": t["title"]} for t in draft["tracks"]]
    return env.post(f"/api/admin/cards/drafts/{draft['draftId']}/make", json=body(tracks, title=title), headers=headers)


def wait(env, job_id, headers=ADMIN, timeout=60):
    end = time.time() + timeout
    while time.time() < end:
        r = env.get(f"/api/admin/abs-import/jobs/{job_id}", headers=headers())
        assert r.status_code == 200, r.text
        if r.json()["status"] != "running" and job_id not in abs_import._tasks:
            return r.json()
        time.sleep(0.1)
    raise AssertionError("job did not finish")


def make_card(env, headers=PA, title="My Story"):
    r = make_draft(env, headers())
    assert r.status_code == 201, r.text
    job = start_make(env, headers(), r.json(), title)
    assert job.status_code == 201, job.text
    return wait(env, job.json()["jobId"])["results"][0]


def approve(env, sid, headers=ADMIN):
    return env.post(f"/api/admin/card-submissions/{sid}/approve", headers=headers())


def decline(env, sid, **body_):
    return env.post(f"/api/admin/card-submissions/{sid}/decline", json=body_ or None, headers=ADMIN())


def add_original(env, headers):
    return env.post("/api/admin/original-cards", json={"link": LINK}, headers=headers())


def original_in_library(env):
    """The admin adds the original card."""
    r = add_original(env, ADMIN)
    assert r.status_code == 201, r.text
    return wait(env, r.json()["jobId"])["results"][0]


# ---------------------------------------------------------------------------
# Who may add
# ---------------------------------------------------------------------------

ADD_ROUTES = (
    ("get", "/api/admin/cards/drafts"),
    ("post", "/api/admin/cards/drafts"),
    ("post", "/api/admin/cards/drafts/0123456789abcdef/files"),
    ("get", "/api/admin/cards/drafts/0123456789abcdef"),
    ("delete", "/api/admin/cards/drafts/0123456789abcdef"),
    ("get", "/api/admin/cards/drafts/0123456789abcdef/cover"),
    ("post", "/api/admin/cards/drafts/0123456789abcdef/cover"),
    ("post", "/api/admin/cards/drafts/0123456789abcdef/make"),
    ("post", "/api/admin/original-cards"),
    ("get", "/api/admin/abs-import/jobs"),
    ("get", "/api/admin/abs-import/jobs/abc"),
    ("post", "/api/admin/abs-import/jobs/abc/cancel"),
)
ADMIN_ONLY = (
    ("get", "/api/admin/card-submissions"),
    ("get", "/api/admin/card-submissions/abc/cover"),
    ("get", "/api/admin/card-submissions/abc/tracks/1/audio"),
    ("post", "/api/admin/card-submissions/abc/approve"),
    ("post", "/api/admin/card-submissions/abc/decline"),
)
FAMILY = (("get", "/api/family/card-submissions"), ("delete", "/api/family/card-submissions/abc"))


def status(env, method, path, headers):
    kwargs = {"headers": headers}
    if method == "post":
        kwargs["json"] = {}
    return getattr(env, method)(path, **kwargs).status_code


def queue_token():
    import hashlib

    with get_db() as conn:
        for tid, uid in (("t1", "pa"), ("t2", "root")):
            conn.execute(
                "INSERT INTO api_tokens (id, user_id, name, token_hash, created_at, scope) VALUES (?, ?, 'q', ?, 0, 'queue')",
                (tid, uid, hashlib.sha256((QUEUE_TOKEN + uid).encode()).hexdigest()),
            )
    return [{"Authorization": f"Bearer {QUEUE_TOKEN}{uid}"} for uid in ("pa", "root")]


def test_child_locked_session_and_queue_token_are_refused_everywhere(env):
    locked = PA()
    assert env.post("/api/auth/lock", headers=locked).status_code == 200
    for headers in (KID(), locked, *queue_token()):
        for method, path in ADD_ROUTES + ADMIN_ONLY + FAMILY:
            assert status(env, method, path, headers) == 403, (method, path)
    for method, path in ADMIN_ONLY:
        assert status(env, method, path, PA()) in (401, 403), (method, path)


def test_off_refuses_every_add_route(env):
    mode("hA", "off")
    for method, path in ADD_ROUTES:
        r = getattr(env, method)(path, headers=PA(), **({"json": {}} if method == "post" else {}))
        assert r.status_code == 403, (method, path, r.status_code)
    assert env.get("/api/family/card-submissions", headers=PA()).status_code == 200


def test_add_cards_in_me_and_in_sharing(env):
    me = lambda h: env.get("/api/auth/me", headers=h).json()["user"]["addCards"]  # noqa: E731
    assert (me(PA()), me(PA2()), me(KID()), me(ADMIN())) == ("ask", "ask", "off", "auto")
    r = env.put("/api/admin/households/hA/sharing", json={"addCards": "auto"}, headers=ADMIN())
    assert r.status_code == 200 and r.json()["addCards"] == "auto" and me(PA()) == "auto"
    assert env.put("/api/admin/households/hA/sharing", json={"addCards": "yes"}, headers=ADMIN()).status_code == 422
    assert env.put("/api/admin/households/hA/sharing", json={"addCards": "auto"}, headers=PA()).status_code == 403
    # A new family starts on 'ask'.
    with get_db() as conn:
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('hN', 'n', 'pb', 0)")
        assert conn.execute("SELECT add_cards FROM households WHERE id = 'hN'").fetchone()[0] == "ask"


def test_admin_without_a_family(env):
    with get_db() as conn:
        conn.execute("DELETE FROM household_members WHERE user_id = 'root'")
    headers = bearer("root", "", "admin")
    assert env.get("/api/admin/abs-import/jobs", headers=headers).status_code == 200
    assert env.get("/api/auth/me", headers=headers).json()["user"]["addCards"] == "auto"


# ---------------------------------------------------------------------------
# Ownership and limits
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_another_family_cannot_touch_a_draft_or_job(env):
    draft = make_draft(env, PA()).json()
    base = f"/api/admin/cards/drafts/{draft['draftId']}"
    assert env.get(base, headers=PA2()).status_code == 200  # the same family
    assert env.get(base, headers=ADMIN()).status_code == 200
    assert env.get(base, headers=PB()).status_code == 404
    assert env.delete(base, headers=PB()).status_code == 404
    assert env.get(base + "/cover", headers=PB()).status_code == 404
    assert start_make(env, PB(), draft).status_code == 404
    data = make_audio(env.tmp / "x.mp3", 2, "mp3")
    assert env.post(base + "/files", files=[("files", ("x.mp3", data))], headers=PB()).status_code == 404
    job = start_make(env, PA(), draft).json()["jobId"]
    assert env.get(f"/api/admin/abs-import/jobs/{job}", headers=PB()).status_code == 404
    assert env.post(f"/api/admin/abs-import/jobs/{job}/cancel", headers=PB()).status_code == 404
    assert env.get("/api/admin/abs-import/jobs", headers=PB()).json() == {"jobs": []}
    assert [j["id"] for j in env.get("/api/admin/abs-import/jobs", headers=PA2()).json()["jobs"]] == [job]
    wait(env, job)


@needs_ffmpeg
def test_admin_drafts_and_jobs_and_old_ones_are_admin_only(env):
    admin_draft = make_draft(env, ADMIN()).json()
    old = cards_create.new_draft()["id"]
    for draft_id in (admin_draft["draftId"], old):
        assert env.get(f"/api/admin/cards/drafts/{draft_id}", headers=PA()).status_code == 404
    job = start_make(env, ADMIN(), admin_draft).json()["jobId"]
    wait(env, job)
    assert env.get(f"/api/admin/abs-import/jobs/{job}", headers=PA()).status_code == 404


def test_busy_server_does_not_say_whose(env):
    with get_db() as conn:
        original_cards.create_job(conn, "Zz9_z", "pb", "hB")
    serve(env, {})
    r = add_original(env, PA)
    assert r.status_code == 409 and r.json()["detail"].startswith("The server is busy")
    assert add_original(env, PB).json()["detail"].startswith("A card is already being added")


@needs_ffmpeg
def test_three_open_drafts_per_family(env):
    drafts = [make_draft(env, PA()).json() for _ in range(3)]
    r = make_draft(env, PA2())
    assert r.status_code == 409 and "unfinished" in r.json()["detail"]
    assert make_draft(env, PB()).status_code == 201
    assert make_draft(env, ADMIN()).status_code == 201
    env.delete(f"/api/admin/cards/drafts/{drafts[0]['draftId']}", headers=PA())
    assert make_draft(env, PA()).status_code == 201


def fill_waiting(count, household="hA"):
    with get_db() as conn:
        for n in range(count):
            conn.execute(
                "INSERT INTO card_submissions (id, household_id, kind, card_id, title, status, created_at) VALUES (?, ?, 'share', ?, 't', 'waiting', 0)",
                (f"{household}{n:02d}", household, f"c{n}"),
            )


@needs_ffmpeg
def test_ten_waiting_stops_before_a_download_or_conversion(env):
    draft = make_draft(env, PA()).json()
    fill_waiting(10)
    routes, _a, _b = good_routes(env)
    serve(env, routes)
    for r in (start_make(env, PA(), draft), add_original(env, PA)):
        assert r.status_code == 409 and "10 cards waiting" in r.json()["detail"]
    assert env.calls == [] and env.get("/api/admin/abs-import/jobs", headers=PA()).json() == {"jobs": []}


def test_upload_bodies_are_limited(env):
    env.monkeypatch.setattr(cards_create, "MAX_DRAFT_BYTES", 1000)
    env.monkeypatch.setattr(cards_create, "MAX_DRAFT_FILES", 2)
    r = env.post("/api/admin/cards/drafts", files=[("files", ("a.mp3", b"x" * 100_000))], headers=PA())
    assert r.status_code == 413
    r = env.post("/api/admin/cards/drafts", files=[("files", (f"{n}.mp3", b"x")) for n in range(3)], headers=PA())
    assert r.status_code == 400
    assert not list((env.tmp / "card_drafts").iterdir())


@needs_ffmpeg
def test_playlists_and_broken_zips_are_refused(env):
    other = make_draft(env, PB()).json()
    secret = next((env.tmp / "card_drafts" / other["draftId"]).glob("*.mp3"))
    for text in (f"#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:3,\n{secret}\n#EXT-X-ENDLIST\n", f"ffconcat version 1.0\nfile '{secret}'\n"):
        r = env.post("/api/admin/cards/drafts", files=[("files", ("a.mp3", text.encode()))], headers=PA())
        assert r.status_code == 415, r.text
        assert str(env.tmp) not in r.text
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("a.mp3", b"abc" * 1000)
    broken = bytearray(out.getvalue())
    broken[40:44] = b"\xff\xff\xff\xff"
    r = env.post("/api/admin/cards/drafts", files=[("files", ("a.zip", bytes(broken)))], headers=PA())
    assert r.status_code == 400 and "zip" in r.json()["detail"]


# ---------------------------------------------------------------------------
# Ask, auto, off
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_ask_waits_then_approve_adds_it(env):
    with get_db() as conn:
        conn.execute("UPDATE households SET auto_new_cards = 1 WHERE id = 'hB'")
    result = make_card(env)
    assert result["status"] == "waiting" and "slug" not in result
    sid = result["submissionId"]
    assert waiting_files(env) == [f"{sid}.7z"]
    assert library_slugs() == [] and shared("hA") == [] and shared("hB") == []
    assert env.get("/api/library", headers=ADMIN()).json()["cards"] == []
    with get_db() as conn:
        assert result["cardId"] in abs_cards.taken_card_ids(conn)
    mine = env.get("/api/family/card-submissions", headers=PA2()).json()["submissions"]
    assert [(m["id"], m["status"], m["title"], m["slug"]) for m in mine] == [(sid, "waiting", "My Story", None)]
    assert env.get("/api/family/card-submissions", headers=PB()).json() == {"submissions": []}
    assert env.delete(f"/api/family/card-submissions/{sid}", headers=PB()).status_code == 404
    listed = env.get("/api/admin/card-submissions", headers=ADMIN()).json()["submissions"]
    assert listed[0]["household"] == {"id": "hA", "name": "hA"} and listed[0]["submittedBy"] == {"id": "pa", "name": "pa"}
    assert listed[0]["trackList"][0]["n"] == 1 and listed[0]["trackList"][0]["seconds"] > 2
    cover = env.get(listed[0]["coverUrl"], headers=ADMIN())
    assert cover.status_code == 200 and cover.headers["content-type"] == "image/jpeg"

    r = approve(env, sid)
    assert r.status_code == 200, r.text
    slug = r.json()["submission"]["slug"]
    assert library_slugs() == [slug] and shared("hA") == [slug] and shared("hB") == [slug] and shared("hR") == []
    assert waiting_files(env) == [] and not (env.tmp / "card_submissions" / "listen" / sid).exists()
    with get_db() as conn:
        assert conn.execute("SELECT 1 FROM card_first_seen WHERE card_slug = ?", (slug,)).fetchone()
    assert approve(env, sid).status_code == 409 and decline(env, sid).status_code == 409
    assert env.delete(f"/api/family/card-submissions/{sid}", headers=PA()).status_code == 409
    mine = env.get("/api/family/card-submissions", headers=PA()).json()["submissions"]
    assert mine[0]["status"] == "approved" and mine[0]["slug"] == slug


@needs_ffmpeg
def test_auto_and_admin_go_straight_in(env):
    mode("hA", "auto")
    result = make_card(env)
    assert result["status"] == "created" and shared("hA") == [result["slug"]] and waiting_files(env) == []
    mine = make_card(env, ADMIN, "Admin's")
    assert mine["status"] == "created" and shared("hR") == []


@needs_ffmpeg
def test_mode_is_read_again_when_the_job_finishes(env):
    draft = make_draft(env, PA()).json()
    real = audio_prep.to_mp3

    def turn_off(*args, **kwargs):
        mode("hA", "off")
        return real(*args, **kwargs)

    env.monkeypatch.setattr(audio_prep, "to_mp3", turn_off)
    result = wait(env, start_make(env, PA(), draft).json()["jobId"])["results"][0]
    assert result["status"] == "error" and "turned off" in result["message"]
    assert library_slugs() == [] and waiting_files(env) == []


@needs_ffmpeg
def test_listening(env):
    sid = make_card(env)["submissionId"]
    url = f"/api/admin/card-submissions/{sid}/tracks/1/audio"
    before = activity()
    r = env.get(url, headers=ADMIN())
    assert r.status_code == 200 and r.headers["cache-control"] == "no-store" and len(r.content) > 1000
    part = env.get(url, headers={**ADMIN(), "Range": "bytes=100-199"})
    assert part.status_code == 206 and part.content == r.content[100:200]
    token = ADMIN()["Authorization"].split()[1]
    assert env.get(f"{url}?token={token}").status_code == 200  # a player with no headers
    listing = f"/api/admin/card-submissions?token={token}"
    assert env.get(listing).status_code == 401
    for headers in (PA(), PA2(), PB()):
        assert env.get(url, headers=headers).status_code == 403
    assert env.get(url).status_code == 401
    assert env.get(f"/api/admin/card-submissions/{sid}/tracks/2/audio", headers=ADMIN()).status_code == 404
    assert activity() == before
    with get_db() as conn:
        for table in ("playback_progress", "abs_sessions"):
            assert conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0] == 0
    assert not (env.tmp / "cache" / "audio_tmp").exists()
    assert (env.tmp / "card_submissions" / "listen" / sid / "1.mp3").is_file()
    assert decline(env, sid, reason="Not  this one").status_code == 200
    assert env.get(url, headers=ADMIN()).status_code == 404
    assert not (env.tmp / "card_submissions" / "listen" / sid).exists() and waiting_files(env) == []
    mine = env.get("/api/family/card-submissions", headers=PA()).json()["submissions"][0]
    assert mine["status"] == "declined" and mine["reason"] == "Not this one"


def activity():
    with get_db() as conn:
        return conn.execute("SELECT COUNT(*) FROM activity_logs WHERE event_type LIKE 'stream%'").fetchone()[0]


@needs_ffmpeg
def test_approve_and_decline_at_once_act_once(env):
    sid = make_card(env)["submissionId"]
    real = submissions._place

    def slow(*args):
        time.sleep(0.5)
        return real(*args)

    env.monkeypatch.setattr(submissions, "_place", slow)
    codes = []
    threads = [threading.Thread(target=lambda: codes.append(approve(env, sid).status_code)) for _ in range(2)]
    for t in threads:
        t.start()
    time.sleep(0.2)
    codes.append(decline(env, sid).status_code)
    for t in threads:
        t.join()
    assert sorted(codes) == [200, 409, 409] and len(library_slugs()) == 1


@needs_ffmpeg
def test_failed_placing_leaves_it_waiting(env):
    sid = make_card(env)["submissionId"]
    env.monkeypatch.setattr(archives, "index_single_archive", lambda path: None)
    assert approve(env, sid).status_code == 500
    assert waiting_files(env) == [f"{sid}.7z"] and not list((env.tmp / "archives").iterdir())
    assert env.get("/api/admin/card-submissions", headers=ADMIN()).json()["submissions"][0]["status"] == "waiting"


@needs_ffmpeg
def test_withdraw(env):
    sid = make_card(env)["submissionId"]
    assert env.delete(f"/api/family/card-submissions/{sid}", headers=PA2()).json() == {"ok": True}
    assert waiting_files(env) == [] and env.get("/api/family/card-submissions", headers=PA()).json() == {"submissions": []}
    assert approve(env, sid).status_code == 404


# ---------------------------------------------------------------------------
# Original cards
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_original_card_waits_and_keeps_no_link(env, capsys):
    routes, _a, _b = good_routes(env)
    serve(env, routes)
    job = add_original(env, PA).json()["jobId"]
    result = wait(env, job)["results"][0]
    assert result["status"] == "waiting" and result["cardId"] == CARD and "slug" not in result
    assert library_slugs() == []
    calls = len(env.calls)
    again = add_original(env, PA2)
    assert again.status_code == 200
    assert again.json() == {"exists": False, "cardId": CARD, "status": "waiting", "submissionId": result["submissionId"]}
    assert len(env.calls) == calls
    for path in env.tmp.rglob("*"):
        if path.is_file():
            raw = path.read_bytes()
            assert SIG.encode() not in raw and MEDIA_SIG.encode() not in raw, path
    out = capsys.readouterr()
    assert SIG not in out.out + out.err
    url = f"/api/admin/card-submissions/{result['submissionId']}/tracks/2/audio"
    assert env.get(url, headers=ADMIN()).status_code == 200


@needs_ffmpeg
def test_approving_a_card_the_library_got_meanwhile_shares_that_book(env):
    routes, _a, _b = good_routes(env)
    serve(env, routes)
    sid = wait(env, add_original(env, PA).json()["jobId"])["results"][0]["submissionId"]
    book = original_in_library(env)
    r = approve(env, sid)
    assert r.status_code == 200 and r.json()["submission"]["slug"] == book["slug"]
    assert library_slugs() == [book["slug"]] and shared("hA") == [book["slug"]] and waiting_files(env) == []


@needs_ffmpeg
def test_book_already_in_the_library(env):
    routes, _a, _b = good_routes(env)
    serve(env, routes)
    slug = original_in_library(env)["slug"]
    calls = len(env.calls)

    def parent_adds(headers):
        r = add_original(env, headers)
        # The answer is the one a new card gets: nothing about the library.
        assert r.status_code == 201 and set(r.json()) == {"jobId", "cardId"}, r.text
        return wait(env, r.json()["jobId"], headers)

    # ask: the page is read, nothing else, and a request is made which tells nothing about the book.
    job = parent_adds(PA)
    result = job["results"][0]
    assert result == {"itemId": CARD, "cardId": CARD, "title": "The Fox", "status": "waiting",
                      "submissionId": result["submissionId"]}
    assert env.calls[calls:] == [LINK] and job["total"] == 1 == job["done"]
    sid = result["submissionId"]
    again = add_original(env, PA2)
    assert again.status_code == 200
    assert again.json() == {"exists": False, "cardId": CARD, "status": "waiting", "submissionId": sid}
    assert env.calls[calls:] == [LINK]
    mine = env.get("/api/family/card-submissions", headers=PA()).json()["submissions"][0]
    assert (mine["kind"], mine["title"], mine["slug"]) == ("share", "", None) and shared("hA") == []
    listed = env.get("/api/admin/card-submissions", headers=ADMIN()).json()["submissions"][0]
    assert listed["title"] == "The Fox" and listed["slug"] == slug and len(listed["trackList"]) == 2
    assert env.get(listed["coverUrl"], headers=ADMIN()).status_code == 200
    assert env.get(f"/api/admin/card-submissions/{sid}/tracks/1/audio", headers=ADMIN()).status_code == 200
    assert approve(env, sid).status_code == 200 and shared("hA") == [slug]

    # auto: shared once the page has proved the link.
    mode("hB", "auto")
    result = parent_adds(PB)["results"][0]
    assert result == {"itemId": CARD, "cardId": CARD, "title": "The Fox", "status": "created", "slug": slug}
    assert shared("hB") == [slug] and env.calls[calls:] == [LINK, LINK]

    # A family that sees the book is told at once.
    r = add_original(env, PB)
    assert r.status_code == 200 and r.json() == {"exists": True, "cardId": CARD, "slug": slug, "title": "The Fox"}
    assert env.calls[calls:] == [LINK, LINK] and library_slugs() == [slug]


@pytest.mark.parametrize("family_mode_", ["auto", "ask"])
@pytest.mark.parametrize("answer", [
    (200, "text/html", page(None)),  # a wrong signature
    (200, "text/html", b""),
    (200, "text/html", page(contentId="Zzzzz")),
    (404, "text/html", b"no"),
])
@needs_ffmpeg
def test_a_made_up_link_shares_nothing(env, family_mode_, answer):
    routes, _a, _b = good_routes(env)
    serve(env, routes)
    original_in_library(env)
    mode("hA", family_mode_)
    serve(env, {PAGE: answer})
    calls = len(env.calls)
    r = add_original(env, PA)
    assert r.status_code == 201, r.text
    assert wait(env, r.json()["jobId"], PA)["results"][0]["status"] == "error"
    assert env.calls[calls:] == [LINK] and shared("hA") == []
    assert env.get("/api/family/card-submissions", headers=PA()).json() == {"submissions": []}


# ---------------------------------------------------------------------------
# Drafts list
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_drafts_list(env):
    def listed(headers):
        r = env.get("/api/admin/cards/drafts", headers=headers())
        assert r.status_code == 200, r.text
        return r.json()["drafts"]

    assert listed(PA) == []
    first = make_draft(env, PA(), "01 - First.mp3").json()
    second = make_draft(env, PA2(), "01 - Second.mp3", seconds=2).json()
    other = make_draft(env, PB()).json()
    admins = make_draft(env, ADMIN()).json()

    mine = listed(PA)
    assert [d["draftId"] for d in mine] == [second["draftId"], first["draftId"]]
    assert set(mine[0]) == {"draftId", "createdAt", "updatedAt", "tracks", "seconds", "title"}
    assert mine[0]["title"] == "Second" and mine[0]["tracks"] == 1 and abs(mine[0]["seconds"] - 2) < 0.5
    assert mine[0]["updatedAt"] >= mine[0]["createdAt"] > 0
    assert listed(PB)[0]["draftId"] == other["draftId"] and len(listed(PB)) == 1
    assert [d["draftId"] for d in listed(ADMIN)] == [admins["draftId"]]

    with get_db() as conn:
        cards_create.create_job(conn, first["draftId"], {}, "pa", 1, "hA")
    assert [d["draftId"] for d in listed(PA)] == [second["draftId"]]
    env.delete(f"/api/admin/cards/drafts/{second['draftId']}", headers=PA())
    assert listed(PA) == []


# ---------------------------------------------------------------------------
# Cleanup, deleted families and people
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_restart_keeps_waiting_cards_and_removes_strays(env):
    sid = make_card(env)["submissionId"]
    env.get(f"/api/admin/card-submissions/{sid}/tracks/1/audio", headers=ADMIN())
    folder = env.tmp / "card_submissions"
    (folder / "0000000000000000.7z").write_bytes(b"x")
    (folder / ".aaaa.part").write_bytes(b"x")
    submissions.cleanup()  # while running, a fresh file may belong to a job that has no row yet
    assert len(waiting_files(env)) == 3
    with get_db() as conn:
        conn.execute("UPDATE card_submissions SET status = 'deciding'")
    submissions.cleanup(startup=True)
    assert waiting_files(env) == [f"{sid}.7z"] and not list((folder / "listen").iterdir())
    assert env.get("/api/admin/card-submissions", headers=ADMIN()).json()["submissions"][0]["id"] == sid
    (folder / f"{sid}.7z").unlink()
    submissions.cleanup(startup=True)
    mine = env.get("/api/family/card-submissions", headers=PA()).json()["submissions"][0]
    assert mine["status"] == "declined" and mine["reason"] == submissions.LOST_MESSAGE


@needs_ffmpeg
def test_deleted_family_and_person(env):
    sid = make_card(env)["submissionId"]
    with get_db() as conn:
        conn.execute("DELETE FROM users WHERE id = 'pa2'")
        conn.execute("UPDATE card_submissions SET submitted_by = 'pa2'")
    assert env.get("/api/admin/card-submissions", headers=ADMIN()).json()["submissions"][0]["submittedBy"] is None
    r = env.request("DELETE", "/api/admin/households/hA", json={"confirm": True}, headers=ADMIN())
    assert r.status_code == 200, r.text
    assert waiting_files(env) == [] and approve(env, sid).status_code == 404
