"""YouTube audio through the helper. The helper and the picture server are fakes: nothing leaves the machine."""
import json
import time

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_import, cards_create, sources, youtube
from backend.auth import create_access_token
from backend.db import get_db
from backend.routes_abs_import import router as jobs_router
from backend.routes_cards_create import router as cards_router
from backend.routes_sources import router as sources_router
from backend.routes_youtube import router as youtube_router

from .test_abs_cards import ROOT
from .test_cards_create import make_audio, needs_ffmpeg
from .test_sources import client, jpeg, wait  # noqa: F401  (client is a fixture)

A_, B, C, D = "a" * 11, "b" * 11, "c" * 11, "d" * 11
LINK = "https://www.youtube.com/playlist?list=PLstories"


class Helper:
    """The ytdl container: a playlist, and what each video's fetch does (a list of the states it reports)."""

    def __init__(self, audio: bytes = b"") -> None:
        self.audio = audio
        self.videos = [
            {"id": A_, "title": "Story Time - The Fox (Official Video)", "author": "Tales", "duration": 60, "available": True},
            {"id": B, "title": "Story Time - The Owl | Tales", "author": "Tales", "duration": 70, "available": True},
            {"id": C, "title": "[Private video]", "author": "", "duration": None, "available": False, "code": "private"},
            {"id": D, "title": "Story Time - Live", "author": "Tales", "duration": None, "available": False, "live": True},
        ]
        self.states: dict[str, list[dict]] = {}
        self.calls: list[tuple[str, str]] = []
        self.busy = False
        self.fetching: dict[str, str] = {}

    def __call__(self, request: httpx.Request) -> httpx.Response:
        method, path = request.method, request.url.path
        self.calls.append((method, path))
        if path == "/version":
            return httpx.Response(200, json={"version": "2026.01.01", "autoUpdate": True, "busy": None, "extra": 1})
        if path in ("/update", "/rollback"):
            if self.busy:
                return httpx.Response(409, json={"code": "busy", "message": "An update is already going."})
            return httpx.Response(202, json={"version": "2026.01.01", "busy": path[1:]})
        if path == "/auto-update":
            return httpx.Response(200, json={"autoUpdate": json.loads(request.content)["enabled"]})
        if path == "/list":
            return httpx.Response(200, json={
                "kind": "playlist", "id": "PLstories", "title": "Story Time", "author": "Tales", "description": "Bedtime.",
                "videos": self.videos, "more": False,
            })
        if path == "/fetch":
            video = json.loads(request.content)["videoId"]
            fetch_id = video[0] * 32
            self.fetching[fetch_id] = video
            return httpx.Response(202, json={"fetchId": fetch_id})
        fetch_id = path.split("/")[2]
        if method == "DELETE":
            return httpx.Response(200, json={"ok": True})
        if path.endswith("/file"):
            return httpx.Response(200, content=self.audio, headers={"content-type": "audio/mp4"})
        states = self.states.get(self.fetching[fetch_id]) or [{"status": "done"}]
        return httpx.Response(200, json=states.pop(0) if len(states) > 1 else states[0])


@pytest.fixture
def yt(client, monkeypatch):  # noqa: F811
    client.app.include_router(youtube_router)
    helper = Helper()
    monkeypatch.setenv("YTDL_URL", "http://ytdl:8000")
    monkeypatch.setattr(youtube, "_transport", httpx.MockTransport(helper))
    monkeypatch.setattr(youtube, "POLL_SECONDS", 0.01)
    pictures: list[str] = []

    def serve(request: httpx.Request) -> httpx.Response:
        pictures.append(str(request.url))
        assert request.url.host == "i.ytimg.com"
        if "maxres" in request.url.path:
            return httpx.Response(404)
        return httpx.Response(200, content=jpeg(), headers={"content-type": "image/jpeg"})

    monkeypatch.setattr(sources, "_transport", httpx.MockTransport(serve))
    sources._cache.clear()
    youtube._pictures.clear()
    client.helper, client.pictures = helper, pictures
    client.headers.update(ROOT())
    return client


def start(client, videos, url=LINK):
    response = client.post("/api/admin/youtube/import", json={"url": url, "videos": videos})
    assert response.status_code == 201, response.text
    return response.json()["jobId"]


def test_an_album_is_named_without_the_word_album(yt, monkeypatch):
    def answer(request):
        body = {"kind": "playlist", "id": "MPREb_abc", "title": "Album - Sadness", "author": "K", "videos": yt.helper.videos}
        return httpx.Response(200, json=body)

    monkeypatch.setattr(youtube, "_transport", httpx.MockTransport(answer))
    found = yt.post("/api/admin/youtube/list", json={"url": "https://music.youtube.com/browse/MPREb_abc"}).json()
    assert found["title"] == "Sadness"


def test_only_the_server_admin(yt):
    headers = {"Authorization": f"Bearer {create_access_token('pa', 'parentA', 'parent')}"}
    for method, path, body in (
        ("get", "status", None), ("post", "update", None), ("post", "rollback", None), ("put", "auto-update", {"enabled": True}),
        ("post", "list", {"url": LINK}), ("get", f"thumb/{A_}", None), ("post", "import", {"url": LINK, "videos": [A_]}),
    ):
        response = yt.request(method, f"/api/admin/youtube/{path}", json=body, headers=headers)
        assert response.status_code == 403, path
    assert yt.helper.calls == []


def test_status_update_and_a_helper_that_is_gone(yt, monkeypatch):
    status = yt.get("/api/admin/youtube/status").json()
    assert status["configured"] and status["available"] and status["version"] == "2026.01.01"
    assert status["latest"] is None and "extra" not in status
    response = yt.post("/api/admin/youtube/update")
    assert response.status_code == 202 and response.json()["busy"] == "update"
    assert yt.put("/api/admin/youtube/auto-update", json={"enabled": False}).json()["autoUpdate"] is False
    yt.helper.busy = True
    assert yt.post("/api/admin/youtube/rollback").status_code == 409

    def down(request):
        raise httpx.ConnectError("no")

    monkeypatch.setattr(youtube, "_transport", httpx.MockTransport(down))
    status = yt.get("/api/admin/youtube/status").json()
    assert (status["configured"], status["available"], status["version"]) == (True, False, None)
    for response in (yt.post("/api/admin/youtube/update"), yt.post("/api/admin/youtube/list", json={"url": LINK})):
        assert (response.status_code, response.json()["detail"]) == (503, youtube.NOT_RUNNING)
    monkeypatch.setenv("YTDL_URL", "")
    assert yt.get("/api/admin/youtube/status").json()["configured"] is False
    assert yt.post("/api/admin/youtube/import", json={"url": LINK, "videos": [A_]}).status_code == 503


def test_list_and_pictures(yt):
    found = yt.post("/api/admin/youtube/list", json={"url": LINK}).json()
    assert (found["kind"], found["title"], found["author"], found["coverUrl"]) == (
        "playlist", "Story Time", "Tales", f"/api/admin/youtube/thumb/{A_}")
    assert [(v["title"], v["reason"]) for v in found["videos"]] == [
        ("The Fox", None), ("The Owl", None), ("[Private video]", "This video is private"),
        ("Story Time - Live", "Live videos can't be added")]
    picture = yt.get(found["coverUrl"])
    assert picture.status_code == 200 and picture.content == jpeg()
    yt.get(found["coverUrl"])
    assert yt.pictures == [f"https://i.ytimg.com/vi/{A_}/mqdefault.jpg"]
    assert yt.get("/api/admin/youtube/thumb/..%2F..%2Fx").status_code == 404
    before = len(yt.helper.calls)
    for url in ("https://example.com/watch?v=" + A_, "file:///etc/passwd", "https://youtube.com.evil.example/x"):
        response = yt.post("/api/admin/youtube/list", json={"url": url})
        assert (response.status_code, response.json()["detail"]) == (400, "That isn't a YouTube link")
    assert len(yt.helper.calls) == before


@pytest.mark.parametrize(
    "title,channel,tidy",
    [
        ("Song (Official Music Video)", "", "Song"), ("Song [Official Audio] (Lyrics)", "", "Song"),
        ("Song | My Channel", "My Channel", "Song"), ("Song | Part 2", "Other", "Song | Part 2"),
        ("(Lyrics)", "", "(Lyrics)"), ("The Making of a Video", "", "The Making of a Video"),
    ],
)
def test_tidy_titles(title, channel, tidy):
    assert youtube._tidy(title, channel) == tidy


def test_shared_start():
    assert youtube._without_shared_start(["Show: One", "Show: Two"]) == ["One", "Two"]
    assert youtube._without_shared_start(["The Cat", "The Cow"]) == ["The Cat", "The Cow"]
    assert youtube._without_shared_start(["Show - ", "Show - Two"]) == ["Show - ", "Show - Two"]


@needs_ffmpeg
def test_import_in_playlist_order_with_chapters(yt, tmp_path):
    path = make_audio(tmp_path / "a.m4a", 4, "ipod", chapters=[("One", 0, 2), ("Two", 2, 4)])
    yt.helper.audio = path
    job = wait(yt, start(yt, [B, C, A_]))
    result = job["results"][0]
    assert (job["sourceId"], result["status"], result["title"]) == ("youtube", "created", "Story Time")
    assert [f["message"] for f in result["failed"]] == ["This video is private"]
    assert result["prefill"]["author"] == "Tales" and result["prefill"]["description"] == "Bedtime."
    assert result["prefill"]["coverUrl"]
    draft = yt.get(f"/api/admin/cards/drafts/{result['draftId']}").json()
    assert [t["title"] for t in draft["tracks"]] == ["The Fox", "The Owl"]
    assert all(len(t["chapters"]) == 2 for t in draft["tracks"]), draft["tracks"][0]
    assert not draft.get("podcast")
    assert draft["cover"] == {"available": True, "source": "upload", "from": "youtube", "upload": True, "embedded": False, "ai": False}
    assert yt.helper.calls.count(("DELETE", "/fetch/" + "a" * 32)) == 1
    assert yt.pictures[-2:] == [f"https://i.ytimg.com/vi/{A_}/{n}.jpg" for n in ("maxresdefault", "mqdefault")]
    with get_db() as db:
        events = [r["event_type"] for r in db.execute("SELECT * FROM activity_logs")]
    assert "youtube_import_start" in events and "source_import" in events


@needs_ffmpeg
def test_a_failed_video_can_be_retried(yt, tmp_path):
    yt.helper.audio = make_audio(tmp_path / "a.m4a", 2, "ipod")
    yt.helper.states[A_] = [{"status": "error", "code": "refused", "message": "YouTube is refusing downloads right now. Try again later."}]
    job = wait(yt, start(yt, [A_, B]))
    result = job["results"][0]
    assert result["status"] == "created" and [f["title"] for f in result["failed"]] == ["The Fox"]
    yt.helper.states.clear()
    again = yt.post(f"/api/admin/sources/jobs/{job['id']}/retry")
    assert again.status_code == 201, again.text
    second = wait(yt, again.json()["jobId"])["results"][0]
    assert second["draftId"] == result["draftId"] and second["failed"] == []
    draft = yt.get(f"/api/admin/cards/drafts/{second['draftId']}").json()
    assert [t["title"] for t in draft["tracks"]] == ["The Fox", "The Owl"]


def test_nothing_downloaded_can_be_retried(yt):
    yt.helper.states[A_] = [{"status": "error", "message": "This video is private."}]
    result = wait(yt, start(yt, [A_]))["results"][0]
    assert (result["status"], result["message"], result["canRetry"]) == ("error", "This video is private.", True)


def test_slow_note_and_cancel(yt):
    yt.helper.states[A_] = [{"status": "waiting"}]
    job_id = start(yt, [A_, B])
    for _ in range(200):
        job = yt.get(f"/api/admin/abs-import/jobs/{job_id}").json()
        if job.get("note"):
            break
        time.sleep(0.02)
    assert job["note"] == youtube.SLOW
    assert yt.post("/api/admin/youtube/import", json={"url": LINK, "videos": [B]}).status_code == 409
    yt.post(f"/api/admin/abs-import/jobs/{job_id}/cancel")
    for _ in range(200):
        if ("DELETE", "/fetch/" + "a" * 32) in yt.helper.calls and job_id not in abs_import._tasks:
            break
        time.sleep(0.02)
    assert ("DELETE", "/fetch/" + "a" * 32) in yt.helper.calls
    job = yt.get(f"/api/admin/abs-import/jobs/{job_id}").json()
    assert job["status"] == "cancelled" and "note" not in job
    assert yt.helper.calls.count(("POST", "/fetch")) == 1  # the second video was never asked for
    assert not list(cards_create.drafts_dir().glob("*/incoming-*"))


def test_a_long_audiobook_can_be_added():
    video = {"id": A_, "available": True}
    assert youtube._reason({**video, "duration": 7 * 3600 + 1140}) is None
    assert youtube._reason({**video, "duration": youtube.MAX_SECONDS}) is None
    assert youtube._reason({**video, "duration": youtube.MAX_SECONDS + 1}) == "This video is longer than 16 hours"
