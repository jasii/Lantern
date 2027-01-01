"""Podcasts, retrying failed files and refreshing a podcast card. All HTTP is mocked (httpx.MockTransport); real ffmpeg makes
the test audio.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_podcasts.py
"""
import json
import os
import sqlite3
import time

os.environ.setdefault("JWT_SECRET", "x" * 48)

import httpx
import pytest
from fastapi.testclient import TestClient

from backend import abs_cards, archives, audio_prep, card_refresh, cards_create, podcasts, routes_library, routes_podcasts, sources
from backend.db import get_db
from backend.tests.test_abs_cards import A, ROOT
from backend.tests.test_cards_create import make_audio, needs_ffmpeg
from backend.tests.test_sources import IA_META, client, jpeg, serve, wait  # noqa: F401 (client is a fixture)

FEED = "https://pods.example/feed.xml?auth=SECRETTOKEN"
ITEM = ('<item><title>{t}</title><guid>{g}</guid><pubDate>Mon, {d:02d} Jan 2024 10:00:00 GMT</pubDate>'
        '<itunes:duration>1:05</itunes:duration><description>&lt;p&gt;{long}&lt;/p&gt;</description>'
        '<enclosure url="{u}" type="audio/mpeg" length="123"/></item>')


def rss(*numbers, extra=""):
    items = "".join(
        ITEM.format(t=f"Episode {n}", g=f"g{n}", d=n, long="x" * 400, u=f"http://cdn.example/e{n}.mp3") for n in numbers
    )
    return (
        '<?xml version="1.0"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>'
        "<title>Tiny Tales</title><itunes:author>Ann</itunes:author><description>Stories</description><language>en</language>"
        f'<itunes:image href="http://cdn.example/cover.jpg"/>{items}{extra}</channel></rss>'
    ).encode()


def episode_id(n):
    import hashlib

    return hashlib.sha256(f"g{n}".encode()).hexdigest()[:16]


@pytest.fixture()
def pod(client, monkeypatch):
    cache = client.tmp / "cache"
    cache.mkdir()
    for mod in (archives, abs_cards, routes_library):
        monkeypatch.setattr(mod, "CACHE_DIR", cache)
    monkeypatch.setattr(archives, "ARCHIVES_DIR", client.tmp / "archives")
    monkeypatch.setattr(archives, "AUDIO_TMP_DIR", client.tmp / "audio-tmp")
    client.app.include_router(routes_podcasts.router)
    client.app.include_router(routes_library.router)
    audio = {n: make_audio(client.tmp / f"src{n}.mp3", seconds=2 + n, freq=300 + 50 * n) for n in range(1, 6)}
    client.feed = [2, 1]
    client.broken = set()
    routes = {
        "https://pods.example/": lambda r: httpx.Response(200, content=rss(*client.feed)),
        "https://cdn.example/cover.jpg": (200, "image/jpeg", jpeg()),
    }
    for n in audio:
        routes[f"https://cdn.example/e{n}.mp3"] = lambda r, n=n: (
            httpx.Response(500) if n in client.broken else httpx.Response(200, headers={"content-type": "audio/mpeg"}, content=audio[n])
        )
    serve(client, routes)
    return client


def result_of(c, response):
    assert response.status_code == 201, response.text
    return wait(c, response.json()["jobId"])["results"][0]


def start_import(c, numbers):
    return c.post("/api/admin/podcasts/import", json={"url": FEED, "episodes": [episode_id(n) for n in numbers]}, headers=ROOT())


def draft(c, draft_id):
    return c.get(f"/api/admin/cards/drafts/{draft_id}", headers=ROOT()).json()


def make(c, view, follow=True, tracks=None, auto=False):
    body = {"title": "Tiny Tales", "author": "Ann", "followPodcast": follow, "autoUpdate": auto,
            "tracks": tracks or [{"id": t["id"], "title": t["title"]} for t in view["tracks"]]}
    return c.post(f"/api/admin/cards/drafts/{view['draftId']}/make", json=body, headers=ROOT())


def made_card(c, numbers, auto=False):
    made = result_of(c, start_import(c, numbers))
    result = result_of(c, make(c, draft(c, made["draftId"]), auto=auto))
    assert result["status"] == "created", result
    return result["slug"]


def refresh(c, slug):
    sources._cache.clear()
    return result_of(c, c.post(f"/api/admin/podcasts/cards/{slug}/refresh", headers=ROOT()))


# ---------------------------------------------------------------------------
# Feed, search, addresses
# ---------------------------------------------------------------------------


def test_admin_only(client):
    client.app.include_router(routes_podcasts.router)
    serve(client, {})
    for method, path, body in (
        ("get", "/api/admin/podcasts/search?q=a", None),
        ("post", "/api/admin/podcasts/feed", {"url": FEED}),
        ("post", "/api/admin/podcasts/import", {"url": FEED, "episodes": ["0" * 16]}),
        ("get", "/api/admin/podcasts/cards/x", None),
        ("post", "/api/admin/podcasts/cards/x/refresh", None),
        ("put", "/api/admin/podcasts/cards/x/auto", {"autoUpdate": True}),
        ("delete", "/api/admin/podcasts/cards/x/follow", None),
    ):
        kwargs = {"json": body} if body else {}
        assert client.request(method, path, headers=A(), **kwargs).status_code == 403
    assert client.post("/api/admin/sources/jobs/x/retry", headers=A()).status_code == 403
    assert client.calls == []


def feed_of(c, url=FEED):
    sources._cache.clear()
    return c.post("/api/admin/podcasts/feed", json={"url": url}, headers=ROOT())


def test_feed_is_read_newest_first_and_http_becomes_https(client):
    client.app.include_router(routes_podcasts.router)
    serve(client, {"https://pods.example/": (200, "application/rss+xml", rss(1, 3, 2))})
    r = feed_of(client, FEED.replace("https:", "http:"))
    assert r.status_code == 200, r.text
    body = r.json()
    assert (body["title"], body["author"], body["language"], body["more"]) == ("Tiny Tales", "Ann", "English", False)
    assert body["coverUrl"] == "https://cdn.example/cover.jpg"
    assert [e["title"] for e in body["episodes"]] == ["Episode 3", "Episode 2", "Episode 1"]
    first = body["episodes"][0]
    assert set(first) == {"id", "title", "date", "duration", "size", "description"}
    assert (first["id"], first["duration"], first["size"], len(first["description"])) == (episode_id(3), 65, 123, 300)
    assert client.calls == [FEED]
    assert "SECRETTOKEN" not in r.text
    again = client.post("/api/admin/podcasts/feed", json={"url": FEED}, headers=ROOT())
    assert again.status_code == 200 and len(client.calls) == 1  # cached


@pytest.mark.parametrize(
    "url",
    [
        "https://private.lan/feed?auth=SECRETTOKEN",
        "https://user:SECRETTOKEN@pods.example/feed",
        "https://pods.example:8443/SECRETTOKEN",
        "ftp://pods.example/SECRETTOKEN",
        "file:///etc/SECRETTOKEN",
    ],
)
def test_bad_and_private_addresses_are_refused_without_echoing_them(client, url):
    client.app.include_router(routes_podcasts.router)
    serve(client, {})
    r = feed_of(client, url)
    assert r.status_code == 400 and "SECRETTOKEN" not in r.text
    assert client.calls == []


@pytest.mark.parametrize("target", ["https://private.lan/x", "http://private.lan/x", "https://pods.example:8443/x"])
def test_redirects_to_private_addresses_are_refused(client, target):
    client.app.include_router(routes_podcasts.router)
    serve(client, {"https://pods.example/": lambda r: httpx.Response(302, headers={"location": target})})
    r = feed_of(client)
    assert r.status_code == 400 and "SECRETTOKEN" not in r.text
    assert client.calls == [FEED]


def test_redirect_to_http_is_asked_for_over_https(client):
    client.app.include_router(routes_podcasts.router)
    serve(client, {
        "https://pods.example/": lambda r: httpx.Response(301, headers={"location": "http://other.example/f"}),
        "https://other.example/f": (200, "text/xml", rss(1)),
    })
    assert feed_of(client).status_code == 200
    assert client.calls[-1] == "https://other.example/f"


def test_a_long_chain_of_redirects_is_followed_up_to_the_limit(client):
    """Podcast audio passes through one tracking service after another; seven is common."""
    client.app.include_router(routes_podcasts.router)

    def chain(length):
        def hop(request):
            n = int(request.url.path.rsplit("/", 1)[-1])
            if n == length:
                return httpx.Response(200, headers={"content-type": "text/xml"}, content=rss(1))
            return httpx.Response(302, headers={"location": f"https://hop.example/{n + 1}"})

        return {"https://pods.example/": lambda r: httpx.Response(302, headers={"location": "https://hop.example/1"}),
                "https://hop.example/": hop}

    serve(client, chain(7))
    assert feed_of(client).status_code == 200
    serve(client, chain(10_000))
    before = len(client.calls)
    assert feed_of(client).status_code == 502
    assert len(client.calls) - before == sources.MAX_REDIRECTS + 1


def test_feed_errors(client):
    client.app.include_router(routes_podcasts.router)
    declared = b'<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY a "aaaa">]><rss version="2.0"><channel><title>&a;</title></channel></rss>'
    wide = '<?xml version="1.0" encoding="UTF-16"?><!DOCTYPE rss><rss><channel/></rss>'.encode("utf-16")
    for status, body, expected in (
        (200, declared, 422), (200, wide, 422), (200, b"<html></html>", 422), (200, b"not xml", 422),
        (200, rss(), 404), (500, b"", 502), (200, b"<rss><channel>" + b" " * (podcasts.FEED_MAX + 1), 502),
    ):
        serve(client, {"https://pods.example/": (status, "text/xml", body)})
        r = feed_of(client)
        assert r.status_code == expected, (body[:60], r.text)
        assert "SECRETTOKEN" not in r.text
        if expected == 422:
            assert r.json()["detail"] == "That isn't a podcast feed"


def test_search(client):
    client.app.include_router(routes_podcasts.router)
    found = {"results": [
        {"collectionId": 5, "feedUrl": "http://pods.example/f", "collectionName": "Tiny Tales", "artistName": "Ann",
         "artworkUrl600": "https://img.example/a.jpg", "trackCount": 12},
        {"collectionId": 6, "collectionName": "No feed"},
    ]}
    serve(client, {"https://itunes.apple.com/search?": (200, "text/javascript", found)})
    r = client.get("/api/admin/podcasts/search?q=tiny%20tales", headers=ROOT())
    assert r.json() == {"results": [{"id": "5", "feedUrl": "https://pods.example/f", "title": "Tiny Tales", "author": "Ann",
                                     "coverUrl": "https://img.example/a.jpg", "episodeCount": 12, "language": ""}]}
    assert client.calls == ["https://itunes.apple.com/search?media=podcast&entity=podcast&limit=25&explicit=No&term=tiny+tales"]
    assert client.get("/api/admin/podcasts/search?q=", headers=ROOT()).status_code == 400
    serve(client, {})
    sources._cache.clear()
    down = client.get("/api/admin/podcasts/search?q=x", headers=ROOT())
    assert down.status_code == 502 and down.json()["results"] == [] and down.json()["hasMore"] is False


# ---------------------------------------------------------------------------
# Import, failed files, retry
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_import_partial_failure_then_retry_keeps_the_order(pod):
    pod.feed = [3, 2, 1]
    pod.broken = {2}
    job = start_import(pod, [3, 1, 2])
    result = result_of(pod, job)
    assert result["status"] == "created"
    assert result["failed"] == [{"title": "Episode 2", "message": "A file could not be downloaded (500)"}]
    assert result["prefill"]["title"] == "Tiny Tales" and result["prefill"]["coverUrl"]
    view = draft(pod, result["draftId"])
    assert view["podcast"] is True and [t["title"] for t in view["tracks"]] == ["Episode 3", "Episode 1"]
    assert view["cover"]["from"] == "podcast"
    shown = pod.get(f"/api/admin/abs-import/jobs/{job.json()['jobId']}", headers=ROOT())
    assert "SECRETTOKEN" not in shown.text and "feedUrl" not in json.dumps(view)

    pod.broken = set()
    sources._cache.clear()
    before = len(pod.calls)
    retry = pod.post(f"/api/admin/sources/jobs/{job.json()['jobId']}/retry", headers=ROOT())
    again = result_of(pod, retry)
    assert (again["status"], again["failed"], again["draftId"], again["prefill"]) == ("created", [], result["draftId"], result["prefill"])
    assert [u for u in pod.calls[before:] if u.endswith(".mp3")] == ["https://cdn.example/e2.mp3"]
    assert [t["title"] for t in draft(pod, result["draftId"])["tracks"]] == ["Episode 3", "Episode 2", "Episode 1"]
    for job_id in (job.json()["jobId"], retry.json()["jobId"]):
        assert pod.post(f"/api/admin/sources/jobs/{job_id}/retry", headers=ROOT()).status_code == 409
    assert pod.post("/api/admin/sources/jobs/nope/retry", headers=ROOT()).status_code == 404


@needs_ffmpeg
def test_nothing_worked_then_retry_makes_a_draft(pod):
    pod.broken = {1, 2}
    job = start_import(pod, [1, 2])
    result = result_of(pod, job)
    assert result["status"] == "error" and result["canRetry"] is True
    assert [f["title"] for f in result["failed"]] == ["Episode 2", "Episode 1"]
    assert not list(cards_create.drafts_dir().iterdir())
    pod.broken = set()
    again = result_of(pod, pod.post(f"/api/admin/sources/jobs/{job.json()['jobId']}/retry", headers=ROOT()))
    assert again["status"] == "created" and again["failed"] == []
    assert [t["title"] for t in draft(pod, again["draftId"])["tracks"]] == ["Episode 2", "Episode 1"]


@needs_ffmpeg
def test_episode_no_longer_in_the_feed_and_unreadable_audio_are_failed_files(pod):
    pod.feed = [1]
    result = result_of(pod, start_import(pod, [1, 4]))
    assert result["status"] == "created"
    assert result["failed"] == [{"title": "Episode", "message": podcasts.GONE}]
    serve(pod, {
        "https://pods.example/": (200, "text/xml", rss(2, 1)),
        "https://cdn.example/e1.mp3": (200, "audio/mpeg", (pod.tmp / "src1.mp3").read_bytes()),
        "https://cdn.example/e2.mp3": (200, "audio/mpeg", b"nothing like audio"),
    })
    sources._cache.clear()
    result = result_of(pod, start_import(pod, [1, 2]))
    assert result["status"] == "created" and [f["title"] for f in result["failed"]] == ["Episode 2"]


@needs_ffmpeg
def test_retry_is_refused_when_the_draft_is_gone_and_archive_imports_retry_too(pod):
    mp3 = (pod.tmp / "src1.mp3").read_bytes()
    routes = {
        "https://archive.org/metadata/fox": (200, "application/json", IA_META),
        "https://archive.org/download/fox/a_01_64kb.mp3": (200, "audio/mpeg", mp3),
    }
    serve(pod, routes)
    job = pod.post("/api/admin/sources/import", json={"source": "archive", "id": "fox"}, headers=ROOT())
    result = result_of(pod, job)
    assert result["status"] == "created" and [f["title"] for f in result["failed"]] == ["Two"]
    job_id = job.json()["jobId"]
    serve(pod, {**routes, "https://archive.org/download/fox/a_02_64kb.mp3": (200, "audio/mpeg", mp3)})
    again = result_of(pod, pod.post(f"/api/admin/sources/jobs/{job_id}/retry", headers=ROOT()))
    assert again["failed"] == [] and len(draft(pod, again["draftId"])["tracks"]) == 2

    serve(pod, routes)
    job = pod.post("/api/admin/sources/import", json={"source": "archive", "id": "fox"}, headers=ROOT())
    cards_create.delete_draft(result_of(pod, job)["draftId"])
    r = pod.post(f"/api/admin/sources/jobs/{job.json()['jobId']}/retry", headers=ROOT())
    assert r.status_code == 409


# ---------------------------------------------------------------------------
# Following and refreshing
# ---------------------------------------------------------------------------


@needs_ffmpeg
def test_follow_needs_whole_episodes(pod):
    made = result_of(pod, start_import(pod, [1, 2]))
    view = draft(pod, made["draftId"])
    extra = make_audio(pod.tmp / "other.mp3", seconds=2)
    view = pod.post(
        f"/api/admin/cards/drafts/{view['draftId']}/files", files=[("files", ("other.mp3", extra, "audio/mpeg"))], headers=ROOT()
    ).json()
    r = make(pod, view)
    assert r.status_code == 422 and r.json()["detail"] == "Only whole episodes can be refreshed later."
    result = result_of(pod, make(pod, view, follow=False))
    assert pod.get(f"/api/admin/podcasts/cards/{result['slug']}", headers=ROOT()).json()["follows"] is False


def card_snapshot(slug):
    card = archives.get_card_by_slug(slug)
    return card, (archives.ARCHIVES_DIR / card["archiveName"]).read_bytes()


@needs_ffmpeg
def test_refresh_rebuilds_in_place_and_moves_what_is_saved(pod):
    slug = made_card(pod, [1, 2])
    before, _ = card_snapshot(slug)
    state = pod.get(f"/api/admin/podcasts/cards/{slug}", headers=ROOT()).json()
    assert (state["follows"], state["keep"], state["episodeCount"]) == (True, 2, 2)
    assert refresh(pod, slug)["status"] == "same"
    assert card_snapshot(slug)[0]["tracks"] == before["tracks"]

    old_two = archives.ensure_audio_extracted(slug, 1, prefetch=False)[2].read_bytes()
    archives.ensure_audio_extracted(slug, 2, prefetch=False)
    with get_db() as db:
        db.execute("INSERT INTO card_overrides (slug, track_titles, track_icons, updated_at) VALUES (?, ?, ?, 0)",
                   (slug, json.dumps({"1": "Second, renamed", "2": "Old one"}), json.dumps({"1": "b" * 32, "2": "a" * 32})))
        db.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                   "VALUES ('root', ?, 1, 1.5, 4, 0, 5)", (slug,))
        db.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                   "VALUES ('pa', ?, 2, 1, 3, 0, 5)", (slug,))
        first = before["tracks"][0]["duration"]
        for time_, title in ((0.5, "in two"), (first + 1.0, "in one")):
            db.execute("INSERT INTO abs_bookmarks (user_id, card_slug, time, title, created_at) VALUES ('root', ?, ?, ?, 0)",
                       (slug, time_, title))

    pod.feed = [3, 2, 1]
    calls = len(pod.calls)
    result = refresh(pod, slug)
    assert (result["status"], result["added"], result["slug"], result["title"]) == ("refreshed", 1, slug, "Tiny Tales")
    assert [u for u in pod.calls[calls:] if u.endswith(".mp3")] == ["https://cdn.example/e3.mp3"]

    after, _ = card_snapshot(slug)
    assert after["archiveName"] == before["archiveName"]
    for key in ("Title", "Author", "CardID", "Category", "CreatedAt"):
        assert after["card"].get(key) == before["card"].get(key)
    assert after["coverUrl"] == before["coverUrl"]
    assert [t["title"] for t in after["tracks"]] == ["Episode 3", "Episode 2"]
    assert archives.ensure_audio_extracted(slug, 2, prefetch=False)[2].read_bytes() == old_two  # copied, not encoded again
    with get_db() as db:
        rows = {r["user_id"]: (r["track_num"], r["position_sec"], r["is_finished"]) for r in
                db.execute("SELECT * FROM playback_progress WHERE card_slug = ?", (slug,))}
        assert rows == {"root": (2, 1.5, 0)}  # followed its episode; the dropped episode's mark is gone
        new_first = after["tracks"][0]["duration"]
        assert [(r["time"], r["title"]) for r in db.execute("SELECT * FROM abs_bookmarks")] == [
            (pytest.approx(new_first + 0.5, abs=0.002), "in two")
        ]
        assert json.loads(db.execute("SELECT track_titles FROM card_overrides").fetchone()[0]) == {"2": "Second, renamed"}
        assert json.loads(db.execute("SELECT track_icons FROM card_overrides").fetchone()[0]) == {"2": "b" * 32}
    assert not list(archives.ARCHIVES_DIR.glob(".*"))
    assert not list(pod.tmp.glob("podcast-refresh-*"))


@needs_ffmpeg
@pytest.mark.parametrize("break_it", ["download", "pack", "swap"])
def test_a_failed_refresh_leaves_the_card_untouched(pod, monkeypatch, break_it):
    slug = made_card(pod, [1, 2])
    _, bytes_before = card_snapshot(slug)
    with get_db() as db:
        row_before = dict(card_refresh.get_row(db, slug))
        db.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                   "VALUES ('root', ?, 2, 1, 4, 0, 5)", (slug,))
    pod.feed = [4, 3, 2, 1]

    def boom(*_args, **_kwargs):
        raise OSError("boom")

    if break_it == "download":
        pod.broken = {4}
    elif break_it == "pack":
        monkeypatch.setattr(card_refresh, "_read_back", boom)
    else:  # after the new archive is in place
        monkeypatch.setattr(card_refresh.os, "replace", _fail_first_replace(card_refresh.os.replace))
    result = refresh(pod, slug)
    assert result["status"] == "error" and result["message"]
    if break_it == "download":
        assert "Episode 4" in result["message"]
    assert card_snapshot(slug)[1] == bytes_before
    with get_db() as db:
        assert dict(card_refresh.get_row(db, slug)) == row_before
        assert db.execute("SELECT track_num FROM playback_progress").fetchone()[0] == 2
    assert not list(archives.ARCHIVES_DIR.glob(".*"))


def _fail_first_replace(real):
    state = {"done": False}

    def replace(src, dst):
        real(src, dst)
        if not state["done"] and str(dst).endswith(".7z"):
            state["done"] = True
            raise OSError("boom")

    return replace


@needs_ffmpeg
def test_a_finished_card_starts_at_the_new_episode(pod):
    slug = made_card(pod, [1, 2])
    length = archives.get_card_by_slug(slug)["tracks"][0]["duration"]
    with get_db() as db:
        db.execute("INSERT INTO playback_progress (user_id, card_slug, track_num, position_sec, total_sec, is_finished, updated_at) "
                   "VALUES ('root', ?, 1, ?, ?, 1, 5)", (slug, length, length))
    pod.feed = [3, 2, 1]
    assert refresh(pod, slug)["status"] == "refreshed"
    first = archives.get_card_by_slug(slug)["tracks"][0]
    assert first["title"] == "Episode 3"
    with get_db() as db:
        row = db.execute("SELECT track_num, position_sec, total_sec, is_finished, updated_at FROM playback_progress").fetchone()
    assert tuple(row) == (1, 0, pytest.approx(first["duration"], abs=0.002), 0, pytest.approx(5.001))


@needs_ffmpeg
def test_auto_update_keeps_hand_picked_older_episodes(pod):
    pod.feed = [4, 3, 2, 1]
    slug = made_card(pod, [1, 2], auto=True)
    assert look(pod, slug) == []  # 3 and 4 were out already when the card was made
    pod.feed = [5, 4, 3, 2, 1]
    assert len(look(pod, slug)) == 1
    assert titles(slug) == ["Episode 5", "Episode 2"]
    assert len(look(pod, slug)) == 1  # nothing newer since
    assert refresh(pod, slug)["status"] == "refreshed"  # asked for by hand: the newest ones
    assert titles(slug) == ["Episode 5", "Episode 4"]


@needs_ffmpeg
def test_auto_update_of_a_card_from_before_seen_was_kept(pod):
    pod.feed = [4, 3, 2, 1]
    slug = made_card(pod, [1, 2], auto=True)
    with get_db() as db:
        state = json.loads(card_refresh.get_row(db, slug)["episodes_json"])
        assert state.pop("seen")
        db.execute("UPDATE podcast_cards SET episodes_json = ?", (json.dumps(state),))
    assert look(pod, slug) == []
    with get_db() as db:  # made before episode 4 came out
        db.execute("UPDATE podcast_cards SET updated_at = ?", (podcasts._date("Wed, 03 Jan 2024 12:00:00 GMT"),))
    assert len(look(pod, slug)) == 1
    assert titles(slug) == ["Episode 4", "Episode 2"]


@needs_ffmpeg
def test_episodes_past_the_card_limit_say_so(pod, monkeypatch):
    size = (pod.tmp / "src2.mp3").stat().st_size
    monkeypatch.setattr(cards_create, "MAX_DRAFT_BYTES", size + 5000)  # the draft's own file counts too
    result = result_of(pod, start_import(pod, [1, 2]))
    assert result["status"] == "created"
    assert [f["title"] for f in result["failed"]] == ["Episode 1"]
    assert result["failed"][0]["message"].startswith("No room left: one card holds at most")


@needs_ffmpeg
def test_small_mp3_episodes_are_kept_and_others_encoded(pod, monkeypatch):
    encoded, copied = [], []
    to_mp3, copy_mp3 = audio_prep.to_mp3, audio_prep.copy_mp3
    monkeypatch.setattr(audio_prep, "to_mp3", lambda *a, **k: (encoded.append(a[0]), to_mp3(*a, **k)))
    monkeypatch.setattr(audio_prep, "copy_mp3", lambda *a, **k: (copied.append(a[0]), copy_mp3(*a, **k)))
    slug = made_card(pod, [1, 2])
    assert (len(copied), encoded) == (2, [])
    assert [t["duration"] for t in archives.get_card_by_slug(slug)["tracks"]] == [pytest.approx(4, abs=0.1), pytest.approx(3, abs=0.1)]
    pod.feed = [3, 2, 1]
    assert refresh(pod, slug)["status"] == "refreshed"
    assert (len(copied), encoded) == (3, [])

    view = draft(pod, result_of(pod, start_import(pod, [1]))["draftId"])
    body = {"title": "Even", "normalise": True, "tracks": [{"id": view["tracks"][0]["id"]}]}
    made = result_of(pod, pod.post(f"/api/admin/cards/drafts/{view['draftId']}/make", json=body, headers=ROOT()))
    assert made["status"] == "created" and (len(copied), len(encoded)) == (3, 1)

    monkeypatch.setattr(cards_create, "COPY_MAX_BIT_RATE", 32_000)  # now the same files are too big
    made_card(pod, [1])
    assert (len(copied), len(encoded)) == (3, 2)


@needs_ffmpeg
def test_stop_following_and_a_deleted_card(pod):
    slug = made_card(pod, [1, 2])
    assert pod.delete(f"/api/admin/podcasts/cards/{slug}/follow", headers=ROOT()).status_code == 204
    assert pod.get(f"/api/admin/podcasts/cards/{slug}", headers=ROOT()).json()["follows"] is False
    assert pod.post(f"/api/admin/podcasts/cards/{slug}/refresh", headers=ROOT()).status_code == 404
    assert pod.get("/api/admin/podcasts/cards/nope", headers=ROOT()).status_code == 404

    first = made_card(pod, [1])
    made_card(pod, [2])  # another card stays, so the folder is not empty
    (archives.ARCHIVES_DIR / archives.get_card_by_slug(first)["archiveName"]).unlink()
    archives.build_library()
    with get_db() as db:
        assert card_refresh.get_row(db, first) is None


# ---------------------------------------------------------------------------
# Updating by itself
# ---------------------------------------------------------------------------


def test_a_table_from_before_auto_update_gets_the_column():
    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    db.execute("CREATE TABLE podcast_cards (card_id TEXT PRIMARY KEY, slug TEXT NOT NULL, feed_url TEXT NOT NULL, "
               "episodes_json TEXT NOT NULL, keep INTEGER NOT NULL, updated_at REAL NOT NULL, checked_at REAL NOT NULL)")
    db.execute("INSERT INTO podcast_cards VALUES ('c', 's', 'u', '{\"episodes\": []}', 1, 0, 0)")
    card_refresh.init_podcast_cards(db)
    card_refresh.init_podcast_cards(db)
    assert card_refresh.status(db, "s")["autoUpdate"] is False


def look(c, slug):
    """Makes the card due and lets the worker look once. Returns the refresh jobs there are."""
    sources._cache.clear()
    with get_db() as db:
        db.execute("UPDATE podcast_cards SET checked_at = 0 WHERE slug = ?", (slug,))
    c.portal.call(card_refresh.auto_update_due)
    with get_db() as db:
        return [r["id"] for r in db.execute("SELECT id FROM abs_import_jobs WHERE source_id = 'podcast-refresh' ORDER BY created_at")]


def titles(slug):
    return [t["title"] for t in archives.get_card_by_slug(slug)["tracks"]]


@needs_ffmpeg
def test_auto_update_is_an_option(pod):
    slug = made_card(pod, [1, 2])
    url = f"/api/admin/podcasts/cards/{slug}"
    assert pod.get(url, headers=ROOT()).json()["autoUpdate"] is False
    pod.feed = [3, 2, 1]
    calls = len(pod.calls)
    assert look(pod, slug) == [] and len(pod.calls) == calls  # off: the feed is not even read

    on = pod.put(f"{url}/auto", json={"autoUpdate": True}, headers=ROOT())
    assert on.status_code == 200 and on.json()["autoUpdate"] is True
    assert len(look(pod, slug)) == 1
    assert titles(slug) == ["Episode 3", "Episode 2"]
    assert pod.get(url, headers=ROOT()).json()["autoUpdate"] is True  # a refresh keeps the choice

    assert pod.put(f"{url}/auto", json={"autoUpdate": False}, headers=ROOT()).json()["autoUpdate"] is False
    pod.delete(f"{url}/follow", headers=ROOT())
    assert pod.put(f"{url}/auto", json={"autoUpdate": True}, headers=ROOT()).status_code == 404
    assert pod.put("/api/admin/podcasts/cards/nope/auto", json={"autoUpdate": True}, headers=ROOT()).status_code == 404


@needs_ffmpeg
def test_auto_update_runs_only_for_a_new_episode_and_not_while_someone_listens(pod):
    slug = made_card(pod, [1, 2], auto=True)
    assert look(pod, slug) == []  # nothing new, so no job to show
    with get_db() as db:
        assert card_refresh.get_row(db, slug)["checked_at"] > 0
    calls = len(pod.calls)
    pod.portal.call(card_refresh.auto_update_due)
    assert len(pod.calls) == calls  # looked at a moment ago

    pod.feed = [3, 2, 1]
    with get_db() as db:
        db.execute("INSERT INTO active_streams (session_id, user_id, username, card_slug, card_title, track_num, track_title, "
                   "started_at, last_heartbeat_at) VALUES ('s', 'root', 'root', ?, 'T', 1, 'T', ?, ?)", (slug, time.time(), time.time()))
    assert look(pod, slug) == []
    with get_db() as db:
        db.execute("UPDATE active_streams SET last_heartbeat_at = ?", (time.time() - card_refresh.LISTENING_SECONDS - 1,))
    assert len(look(pod, slug)) == 1
    assert titles(slug) == ["Episode 3", "Episode 2"]


@needs_ffmpeg
def test_a_failed_auto_update_waits_before_trying_again(pod):
    slug = made_card(pod, [1, 2], auto=True)
    pod.feed = [3, 2, 1]
    pod.broken = {3}
    assert len(look(pod, slug)) == 1
    assert titles(slug) == ["Episode 2", "Episode 1"]
    pod.broken = set()
    assert len(look(pod, slug)) == 1  # still waiting
    card_refresh._auto_wait.clear()
    assert len(look(pod, slug)) == 2
    assert titles(slug) == ["Episode 3", "Episode 2"]
