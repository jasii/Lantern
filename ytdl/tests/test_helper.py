"""The YouTube helper. Nothing leaves the machine: yt-dlp is a small script or a fake runner.

Run with: pytest ytdl/tests
"""
import hashlib
import json
import threading
import time
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

import pytest

import jobs
import links
import listing
import runner
import server
import updates

V = "aaaaaaaaaaa"
REFUSAL = "ERROR: [youtube] x: Sign in to confirm you’re not a bot. Use --cookies\n"
OLD, NEW = "2026.01.01", "2026.02.02"


@pytest.mark.parametrize(
    "text,kind,ident",
    [
        ("https://www.youtube.com/watch?v=aaaaaaaaaaa", "video", V),
        ("youtu.be/aaaaaaaaaaa?si=x", "video", V),
        ("http://m.youtube.com/shorts/aaaaaaaaaaa", "video", V),
        ("https://youtube.com/live/aaaaaaaaaaa?list=PLxx", "video", V),
        ("https://www.youtube.com/embed/aaaaaaaaaaa", "video", V),
        ("https://www.youtube.com/watch?v=aaaaaaaaaaa&list=PLabc", "playlist", "PLabc"),
        ("https://www.youtube.com/watch?v=aaaaaaaaaaa&list=RDaaaaaaaaaaa", "video", V),
        ("https://music.youtube.com/playlist?list=OLAK5uy_abc", "playlist", "OLAK5uy_abc"),
        ("https://music.youtube.com/browse/MPREb_abc", "playlist", "MPREb_abc"),
    ],
)
def test_links(text, kind, ident):
    link = links.parse(text)
    assert (link.kind, link.id) == (kind, ident)
    assert link.url.startswith(("https://www.youtube.com/", "https://music.youtube.com/browse/")) and "si=" not in link.url


@pytest.mark.parametrize(
    "text,status",
    [
        ("https://vimeo.com/1", 400), ("https://youtube.com.evil.example/watch?v=aaaaaaaaaaa", 400),
        ("https://user@youtube.com/watch?v=aaaaaaaaaaa", 400), ("https://youtube.com:8080/watch?v=aaaaaaaaaaa", 400),
        ("file:///etc/passwd", 400), ("--exec=rm", 400), ("https://youtu.be/short", 400), ("", 400),
        ("https://youtube.com/watch?v=aaaaaaaaaaa --exec x", 400), ("https://youtube.com/playlist?list=a%3Bb", 400),
        ("https://youtube.com/playlist?list=WL", 422), ("https://youtube.com/playlist?list=LL", 422),
        ("https://youtube.com/playlist?list=RDxyz", 422), ("https://youtube.com/@someone", 422), ("https://youtube.com/channel/UC1", 422),
    ],
)
def test_links_refused(text, status):
    with pytest.raises(links.LinkError) as info:
        links.parse(text)
    assert info.value.status == status


@pytest.mark.parametrize(
    "stderr,code",
    [
        (REFUSAL, "refused"), ("ERROR: unable to download video data: HTTP Error 403: Forbidden", "refused"),
        ("ERROR: Sign in to confirm your age", "age"), ("ERROR: Private video. Sign in", "private"),
        ("ERROR: Join this channel to get access to members-only content", "members"),
        ("ERROR: Video unavailable. The uploader has not made this video available in your country", "region"),
        ("ERROR: Video unavailable", "removed"), ("ERROR: [youtube] x: This video is unavailable", "removed"),
        ("ERROR: This live event will begin in 2 days", "live"),
        ("ERROR: [youtube] x: This video is not available", "unavailable"),
        ("ERROR: something else", "failed"), ("WARNING: HTTP Error 403\nERROR: boom", "failed"),
    ],
)
def test_classify(stderr, code):
    assert runner.classify(stderr) == code


def test_the_command_is_safe():
    args = runner.command("/x/yt-dlp", ["-J"], "https://www.youtube.com/watch?v=" + V)
    assert args[-2:] == ["--", "https://www.youtube.com/watch?v=" + V]
    for flag in ("--ignore-config", "--no-plugin-dirs", "--no-js-runtimes", "--no-cache-dir", "--socket-timeout"):
        assert flag in args
    assert not any("player_client" in a or "cookies" in a for a in args + jobs.arguments(Path("/tmp/x"), True))


def fake_binary(folder: Path, body: str) -> str:
    path = folder / "fake"
    path.write_text(body)
    return str(path)


def test_cancel_kills_the_whole_group(tmp_path):
    marker = tmp_path / "late"
    child = fake_binary(tmp_path, f"import time\ntime.sleep(1.5)\nopen({str(marker)!r}, 'w')\n")
    binary = tmp_path / "parent"
    binary.write_text(f"import subprocess, sys, time\nsubprocess.Popen([sys.executable, {child!r}])\ntime.sleep(30)\n")
    binary = str(binary)
    cancel = threading.Event()
    threading.Timer(0.5, cancel.set).start()
    started = time.time()
    status, _out, _err = runner.run(binary, [], "u", 30, cancel)
    assert status < 0 and time.time() - started < 5
    time.sleep(2)
    assert not marker.exists()
    assert runner.run(binary, [], "u", 0.3)[0] < 0  # the wall clock limit


class Fake:
    """A fetch runner that plays back answers: "ok", or stderr text."""

    def __init__(self, *answers, info=None):
        self.answers, self.calls, self.info = list(answers), [], info or {"title": "T", "channel": "C", "duration": 10}

    def __call__(self, binary, args, url, limit, cancel=None, on_line=None, cwd=None):
        self.calls.append((url, args))
        answer = self.answers.pop(0) if self.answers else "ok"
        folder = Path(cwd)
        (folder / "info.json").write_text(json.dumps(self.info) + "\n")
        if answer == "ok":
            on_line("PCT  50.0%\n")
            (folder / "audio.m4a").write_bytes(b"sound")
            return 0, "", ""
        if answer == "filtered":
            return 0, "", ""
        return 1, "", answer


def fetches(tmp_path, fake):
    made = jobs.Fetches(tmp_path / "work", lambda: "yt-dlp", threading.Lock(), run=fake)
    now = [1000.0]
    made.waits = []
    made.clock = lambda: now[0]

    def sleep(_event, seconds):
        made.waits.append(seconds)
        now[0] += seconds

    made.sleep = sleep
    made.now = now
    return made


def one(made, video=V):
    fetch_id = made.add(video)
    made.process(fetch_id)
    return fetch_id, made.view(fetch_id)


def test_refusals_are_tried_again_slowly(tmp_path):
    fake = Fake(REFUSAL, REFUSAL, "ok")
    made = fetches(tmp_path, fake)
    fetch_id, view = one(made)
    assert (view["status"], view["tries"], view["title"], view["author"], view["size"]) == ("done", 3, "T", "C", 5)
    assert made.file(fetch_id).read_bytes() == b"sound"
    waits = [w for w in made.waits if w]
    assert 3 < waits[0] < 5 and 6 < waits[1] < 10
    made.waits.clear()
    made.last_end = made.now[0]
    one(made, "bbbbbbbbbbb")
    assert made.waits[0] == pytest.approx(2.0)  # the pause between two videos
    assert made.delete(fetch_id) and made.view(fetch_id) is None and not (tmp_path / "work" / fetch_id).exists()


def test_the_breaker(tmp_path):
    fake = Fake(*[REFUSAL] * 3 * runner.TRIES)
    made = fetches(tmp_path, fake)
    for video in ("a" * 11, "b" * 11, "c" * 11):
        view = one(made, video)[1]
        assert (view["code"], view["tries"]) == ("refused", runner.TRIES)
    assert made.blocked() > 500
    view = one(made, "d" * 11)[1]
    assert view["code"] == "refusing" and view["message"] == runner.REFUSED and len(fake.calls) == 3 * runner.TRIES
    made.now[0] += 601
    assert one(made, "d" * 11)[1]["status"] == "done"


def test_other_errors_are_not_retried_and_their_text_stays_here(tmp_path):
    fake = Fake("ERROR: Private video SECRET", REFUSAL, "filtered", "filtered")
    made = fetches(tmp_path, fake)
    view = one(made)[1]
    assert (view["code"], view["tries"]) == ("private", 1) and "SECRET" not in json.dumps(view)
    fake.info = {"duration": jobs.MAX_SECONDS + 1}
    assert one(made)[1]["code"] == "too_long"
    fake.info = {"live_status": "is_live"}
    assert one(made)[1]["code"] == "live"


def test_a_video_that_is_unavailable_at_random_is_tried_again(tmp_path, monkeypatch):
    gone = "ERROR: [youtube] x: This video is not available"
    made = fetches(tmp_path, Fake(gone, "ok"))
    assert (one(made)[1]["status"], one(made)[1]["status"]) == ("done", "done")
    made = fetches(tmp_path, Fake(*[gone] * 9))
    for video in ("a" * 11, "b" * 11):
        assert one(made, video)[1]["code"] == "unavailable"
    assert one(made, "c" * 11)[1]["status"] == "done"  # four tries each, and it never stops the other downloads

    answers = [(1, "", gone), (0, json.dumps({"id": V, "title": "T", "duration": 7 * 3600}), "")]
    monkeypatch.setattr(listing.runner, "run", lambda *a, **k: answers.pop(0))
    monkeypatch.setattr(listing, "sleep", lambda s: None)
    assert listing.listing("yt-dlp", links.video(V))["videos"][0]["available"]
    answers[:] = [(1, "", gone)] * 4
    with pytest.raises(listing.ListError) as info:
        listing.listing("yt-dlp", links.video(V))
    assert (info.value.code, info.value.status) == ("unavailable", 503)


def test_sponsorblock_down_goes_on_without_it(tmp_path):
    fake = Fake("ERROR: Preprocessing: Unable to communicate with SponsorBlock API: timed out", "ok")
    view = one(fetches(tmp_path, fake))[1]
    assert (view["status"], view["tries"]) == ("done", 1)
    assert "--sponsorblock-remove" in fake.calls[0][1] and "--sponsorblock-remove" not in fake.calls[1][1]


def test_cancel_and_old_files(tmp_path):
    made = fetches(tmp_path, Fake())
    fetch_id = made.add(V)
    made.delete(fetch_id)
    made.process(fetch_id)
    assert made.view(fetch_id) is None
    old, _view = one(made)
    made.now[0] += jobs.KEEP + 1
    made.sweep()
    assert made.view(old) is None and not (tmp_path / "work" / old).exists()
    (tmp_path / "work" / "left").mkdir()
    jobs.Fetches(tmp_path / "work", lambda: "", threading.Lock())
    assert not (tmp_path / "work" / "left").exists()


def test_listing_shapes_and_errors(monkeypatch):
    entries = [{"id": f"{n:011d}", "title": f"T{n}", "channel": "C", "duration": 5.5} for n in range(301)]
    entries[0].update(title="[Private video]", duration=None)
    entries[1]["live_status"] = "is_upcoming"
    link = links.parse("https://youtube.com/playlist?list=PLabc")
    answers = [(1, "", REFUSAL), (0, json.dumps({"title": "P", "uploader": "U", "entries": entries}), "")]
    monkeypatch.setattr(listing.runner, "run", lambda *a, **k: answers.pop(0))
    monkeypatch.setattr(listing, "sleep", lambda s: None)
    found = listing.listing("yt-dlp", link)
    assert (found["kind"], found["title"], found["author"], found["more"], len(found["videos"])) == ("playlist", "P", "U", True, 300)
    assert [(v["available"], v["code"]) for v in found["videos"][:3]] == [(False, "private"), (False, "live"), (True, None)]
    answers[:] = [(1, "", REFUSAL)] * 4
    with pytest.raises(listing.ListError) as info:
        listing.listing("yt-dlp", link)
    assert (info.value.status, str(info.value)) == (503, runner.REFUSED)


class Releases:
    """GitHub and yt-dlp for the updater: version per file content, and what each version does."""

    def __init__(self, tmp_path):
        self.latest, self.broken, self.refused, self.checksum = NEW, set(), set(), None
        self.bundled = tmp_path / "bundled"
        self.bundled.write_text(OLD)

    def fetch(self, url):
        if url == updates.LATEST_API:
            return json.dumps({"tag_name": self.latest}).encode()
        content = self.latest.encode()
        if url.endswith("SHA2-256SUMS"):
            return f"{self.checksum or hashlib.sha256(content).hexdigest()}  yt-dlp\nffff  yt-dlp.exe\n".encode()
        return content

    def run(self, binary, args, url, limit, *_):
        version = Path(binary).read_text()
        if args == ["--version"]:
            return 0, version + "\n", ""
        if version in self.broken:
            return 1, "", "ERROR: broken"
        if version in self.refused:
            return 1, "", REFUSAL
        return 0, "x\n", ""

    def versions(self, tmp_path):
        made = updates.Versions(tmp_path / "data", self.bundled, threading.Lock(), fetch=self.fetch, run=self.run)
        made.sleep = lambda s: None
        return made


def test_update_pass_keep_one_back_and_rollback(tmp_path):
    hub = Releases(tmp_path)
    versions = hub.versions(tmp_path)
    assert versions.version() == OLD
    versions.update()
    assert (versions.version(), versions.state["previous"], versions.state["problem"]) == (NEW, OLD, None)
    hub.latest = "2026.03.03"
    versions.update()
    assert sorted(p.name for p in (tmp_path / "data" / "versions").iterdir()) == [NEW, "2026.03.03"]
    versions.rollback()
    assert (versions.version(), versions.state["previous"]) == (NEW, None)
    versions.update()  # the rolled back one does not come back by itself
    assert versions.version() == NEW
    assert hub.versions(tmp_path).version() == NEW  # remembered over a restart


@pytest.mark.parametrize("how", ["checksum", "broken", "refused"])
def test_a_bad_release_is_not_used(tmp_path, how):
    hub = Releases(tmp_path)
    if how == "checksum":
        hub.checksum = "0" * 64
    else:
        getattr(hub, how).add(NEW)
    versions = hub.versions(tmp_path)
    versions.update()
    assert versions.version() == OLD and NEW in versions.state["problem"]


def test_refusals_of_both_versions_switch_anyway(tmp_path):
    hub = Releases(tmp_path)
    hub.refused = {OLD, NEW}
    versions = hub.versions(tmp_path)
    versions.update()
    assert versions.version() == NEW


def test_no_switch_while_a_fetch_runs_and_a_broken_active_one_falls_back(tmp_path):
    hub = Releases(tmp_path)
    versions = hub.versions(tmp_path)
    versions.run_lock.acquire()
    assert versions.start("update") and not versions.start("rollback")
    time.sleep(0.3)
    assert versions.version() == OLD and versions.busy == "update"
    versions.run_lock.release()
    for _ in range(100):
        if not versions.busy:
            break
        time.sleep(0.05)
    assert versions.version() == NEW
    (tmp_path / "data" / "versions" / NEW / "yt-dlp").write_text("garbage")
    again = hub.versions(tmp_path)
    assert again.version() == OLD and "didn't start" in again.state["problem"]


def test_downloads_only_from_github():
    for url in ("http://github.com/x", "https://example.com/x", "https://github.com:8443/x", "file:///etc/passwd"):
        with pytest.raises(urllib.error.URLError):
            updates.download(url)


def test_http_api(tmp_path, monkeypatch):
    hub = Releases(tmp_path)
    helper = server.Helper(tmp_path / "data", hub.bundled)
    helper.versions = hub.versions(tmp_path)
    helper.fetches = fetches(tmp_path, Fake())
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.handler(helper))
    threading.Thread(target=httpd.serve_forever, daemon=True).start()

    def call(method, path, body=None):
        request = urllib.request.Request(
            f"http://127.0.0.1:{httpd.server_port}{path}", method=method,
            data=json.dumps(body).encode() if body is not None else None, headers={"content-type": "application/json"},
        )
        try:
            with urllib.request.urlopen(request) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as exc:
            return exc.code, exc.read()

    try:
        assert call("GET", "/health")[0] == 200
        status, body = call("POST", "/list", {"url": "https://example.com"})
        assert (status, json.loads(body)["message"]) == (400, links.NOT_A_LINK)
        status, body = call("POST", "/fetch", {"videoId": V})
        assert status == 202
        fetch_id = json.loads(body)["fetchId"]
        assert call("GET", f"/fetch/{fetch_id}/file")[0] == 404
        helper.fetches.process(fetch_id)
        assert json.loads(call("GET", f"/fetch/{fetch_id}")[1])["status"] == "done"
        assert call("GET", f"/fetch/{fetch_id}/file") == (200, b"sound")
        assert call("DELETE", f"/fetch/{fetch_id}")[0] == 200 and call("GET", f"/fetch/{fetch_id}")[0] == 404
        assert call("POST", "/fetch", {"videoId": "../../x"})[0] == 400
        assert json.loads(call("GET", "/version")[1])["version"] == OLD
        assert json.loads(call("PUT", "/auto-update", {"enabled": False})[1])["autoUpdate"] is False
        assert call("POST", "/rollback")[0] == 409
        assert call("POST", "/update")[0] == 202
    finally:
        httpd.shutdown()
