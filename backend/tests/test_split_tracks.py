"""Names and icons for the tracks of a split file, and naming a track from its audio (the services are faked).

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_split_tracks.py
"""
import base64
import io
import json
import os
import tempfile
import urllib.error

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest

from backend import ai, archives, audio_names, audio_prep, card_refresh, cards_create, icon_store, ratelimit
from backend.db import get_db
from backend.tests.test_abs_cards import A, ROOT
from backend.tests.test_card_icons import DRAGON, FOX, card_pictures, library, png, see
from backend.tests.test_cards_create import body, env, make_audio, needs_ffmpeg, one_track, parent, upload, wait  # noqa: F401
from backend.tests.test_podcasts import draft, episode_id, pod, refresh, result_of, start_import  # noqa: F401
from backend.tests.test_sources import client  # noqa: F401 (fixture)


@pytest.fixture()
def split(env, monkeypatch):  # noqa: F811
    """A draft of one 8 second file with the chapters Dragon and "Part 2"."""
    monkeypatch.setattr(icon_store, "ensure_library", lambda db, cards: None)
    env.did, env.tid = one_track(env, 8, chapters=[("Dragon", 0, 4), ("Part 2", 4, 8)])
    env.url = f"/api/admin/cards/drafts/{env.did}"
    view = env.get(env.url, headers=ROOT()).json()
    env.marks = [(c["start"], c["end"]) for c in view["tracks"][0]["chapters"]]
    return env


def piece(env, n, **extra):
    start, end = env.marks[n]
    return {"start": start, "end": end, **extra}


def plan(env, pieces=(), auto=False, headers=None, **track):
    return env.post(
        f"{env.url}/plan",
        json={"tracks": [{"id": env.tid, "title": "Book", "pieces": list(pieces), **track}], "splitChapters": True, "autoIcons": auto},
        headers=headers or ROOT(),
    )


def make_split(env, pieces, auto=False):
    r = env.post(
        f"{env.url}/make",
        json=body([{"id": env.tid, "title": "Book", "pieces": pieces}], splitChapters=True, autoIcons=auto), headers=ROOT(),
    )
    assert r.status_code == 201, r.text
    job = wait(env, r.json()["jobId"])
    assert job["results"][0]["status"] == "created", job
    return job["results"][0]["slug"]


def test_titles_that_say_nothing():
    for title in ("", "  ", "12", "- 3 -", "Part 3", "Chapter 12", "TRACK 02", "Teil 3", "Kapitel 4", "Chapitre 5",
                  "Capítulo 6", "Capitulo 6", "Section 1", "part_7", "Chapter 3."):
        assert cards_create.unnamed(title), title
    for title in ("Title (1/3)", "Part of the plan", "The Dragon", "Chapter 3: The Dragon", "Part", "Room 12", "龍"):
        assert not cards_create.unnamed(title), title


@needs_ffmpeg
def test_piece_titles_and_icons_reach_the_card(split):
    library([("red", "x", "Volcano")])
    start, end = split.marks[1]
    pieces = [
        piece(split, 0, title="  The   cave ", iconNum=9),
        {"start": start + 0.04, "end": end - 0.04, "title": "Early"},
        {"start": start + 0.04, "end": end, "title": "Late", "iconId": DRAGON},  # the last one given wins
        {"start": start + 0.2, "end": end, "title": "Nobody", "iconNum": 4},  # left from an earlier split
    ]
    got = plan(split, pieces).json()
    assert [(t["title"], t["guess"], t["unnamed"]) for t in got["tracks"]] == [("The cave", "Dragon", False), ("Late", "Part 2", False)]
    assert got["total"] == 2 and got["canName"] is False
    slug = make_split(split, pieces)
    card = archives.get_card_by_slug(slug)
    assert [t["title"] for t in card["tracks"]] == ["The cave", "Late"]
    assert card_pictures(slug) == [icon_store.number_icon_bytes(9), png("red")]


@needs_ffmpeg
def test_piece_icons_are_checked_when_they_match(split):
    library([("red", "x", "Volcano")])
    both = plan(split, [piece(split, 0, iconNum=2, iconId=DRAGON)])
    assert both.status_code == 400 and both.json()["detail"] == "A track can't have both a number and a picture"
    unknown = plan(split, [piece(split, 1, iconId="0" * 32)])
    assert unknown.status_code == 400 and unknown.json()["detail"] == "That icon is no longer available"
    made = split.post(f"{split.url}/make", json=body([{"id": split.tid, "split": True, "pieces": [piece(split, 1, iconId="0" * 32)]}]), headers=ROOT())
    assert made.status_code == 400
    assert plan(split, [{"start": 1, "end": 2, "iconNum": 2, "iconId": "0" * 32}]).status_code == 200  # matches nothing
    # A file that stays one track ignores its pieces.
    whole = plan(split, [piece(split, 0, title="x", iconId="0" * 32)], split=False).json()["tracks"]
    assert [(t["title"], t["guess"], t["unnamed"]) for t in whole] == [("Book", "Book", False)]
    assert plan(split, [{"start": 0, "end": 1}] * 501).status_code == 422


@needs_ffmpeg
def test_plan_shows_what_make_writes(split):
    library([("red", "x", "Dragon"), ("orange", "x", "Fox")])
    off = plan(split).json()["tracks"]
    assert [(t["unnamed"], t["icon"]) for t in off] == [(False, None), (True, None)]
    got = plan(split, [piece(split, 1, title="Fox")], auto=True).json()["tracks"]
    assert [t["icon"] for t in got] == [{"id": i, "url": f"/api/icons/{i}.png"} for i in (DRAGON, FOX)]
    assert card_pictures(make_split(split, [piece(split, 1, title="Fox")], auto=True)) == [png("red"), png("orange")]


@needs_ffmpeg
def test_chosen_icons_are_kept_and_not_repeated(split):
    library([("red", "x", "Dragon"), ("orange", "x", "Dragon")])
    first = plan(split, auto=True).json()["tracks"][0]["icon"]["id"]
    other = ({DRAGON, FOX} - {first}).pop()
    pieces = [piece(split, 1, iconId=first)]
    got = plan(split, pieces, auto=True).json()["tracks"]
    assert got[0]["icon"]["id"] == other and got[1]["icon"] is None  # not the one already chosen
    pictures = card_pictures(make_split(split, pieces, auto=True))
    assert pictures == [icon_store.icon_path(other).read_bytes(), icon_store.icon_path(first).read_bytes()]


def test_a_parent_gets_icons_from_their_cards_only_and_cannot_name(env, monkeypatch):  # noqa: F811
    if not audio_prep.available():
        pytest.skip("ffmpeg is not installed")
    head = parent()
    did, tid = one_track(env, 8, chapters=[("Dragon", 0, 4), ("Volcano", 4, 8)], headers=head)
    env.did, env.tid, env.url = did, tid, f"/api/admin/cards/drafts/{did}"
    ai.save_settings("openai", "", "", False, "", "sk-test-secret", False)
    # The index is built here, on first use, from no cards; then given rows the parent does and does not see.
    assert plan(env, auto=True, headers=head).status_code == 200
    library([("red", "mine", "Dragon"), ("blue", "theirs", "Volcano")])
    see(monkeypatch, "mine")
    got = plan(env, auto=True, headers=head).json()
    assert [t["icon"] and t["icon"]["id"] for t in got["tracks"]] == [DRAGON, None]
    assert got["canName"] is False  # the service is set up, but naming is the server admin's
    r = env.post(f"{env.url}/tracks/{tid}/name", json={"start": 0, "end": 4}, headers=head)
    assert r.status_code == 403


# ---------------------------------------------------------------------------
# Naming from the audio
# ---------------------------------------------------------------------------


class Reply(io.BytesIO):
    def __enter__(self):
        return self


@pytest.fixture()
def service(split, monkeypatch, tmp_path):
    """Every call to a service lands in `calls` and is answered from `replies` (a dict, or an exception)."""
    split.calls, split.replies = [], []

    def open_(req, timeout=None):
        split.calls.append(req)
        reply = split.replies.pop(0)
        if isinstance(reply, Exception):
            raise reply
        return Reply(json.dumps(reply).encode())

    monkeypatch.setattr(ai._OPENER, "open", open_)
    split.clips = tmp_path / "clips"
    split.clips.mkdir()
    monkeypatch.setattr(tempfile, "tempdir", str(split.clips))
    return split


def ask(env, start=0, end=4, headers=None):
    return env.post(f"{env.url}/tracks/{env.tid}/name", json={"start": start, "end": end}, headers=headers or ROOT())


def gemini(title):
    return {"candidates": [{"content": {"parts": [{"text": json.dumps({"title": title})}]}}]}


def chat(title):
    return {"choices": [{"message": {"content": json.dumps({"title": title})}}]}


@needs_ffmpeg
def test_naming_with_gemini(service):
    assert plan(service).json()["canName"] is False
    r = ask(service)
    assert r.status_code == 400 and not service.calls
    ai.save_settings("gemini", "", "", False, "", "g-test-secret", False)
    assert plan(service).json()["canName"] is True
    service.replies = [gemini('"The  Sleepy\nDragon"')]
    assert ask(service).json() == {"title": "The Sleepy Dragon"}
    sent = service.calls[0]
    assert sent.full_url.endswith(f"/models/{ai.DEFAULT_MODELS['gemini']}:generateContent")
    assert sent.full_url.startswith(ai.BASE_URLS["gemini"]) and sent.get_header("X-goog-api-key") == "g-test-secret"
    data = json.loads(sent.data)
    inline = data["contents"][0]["parts"][0]["inline_data"]
    assert inline["mime_type"] == "audio/mp3" and len(base64.b64decode(inline["data"])) > 1000
    assert "never" in data["systemInstruction"]["parts"][0]["text"]
    for answer in ("Chapter 3", "Untitled", "Unknown", "", 7, None):
        service.replies = [gemini(answer)]
        assert ask(service).json() == {"title": ""}, answer
    service.replies = [gemini("word " * 40)]
    assert ask(service).json()["title"] == " ".join(["word"] * 16)
    assert not list(service.clips.iterdir())


@needs_ffmpeg
def test_naming_with_openai(service):
    ai.save_settings("openai", "my-model", "", False, "", "sk-test-secret", False)
    service.replies = [{"text": "Chapter one. The fox went out at night."}, chat("The Fox Goes Out")]
    assert ask(service).json() == {"title": "The Fox Goes Out"}
    heard, asked = service.calls
    assert heard.full_url == f"{ai.BASE_URLS['openai']}/audio/transcriptions"
    assert heard.get_header("Authorization") == "Bearer sk-test-secret"
    boundary = heard.get_header("Content-type").partition("boundary=")[2]
    assert boundary and heard.data.endswith(f"\r\n--{boundary}--\r\n".encode())
    assert b'name="model"\r\n\r\ngpt-transcribe\r\n' in heard.data and b'name="response_format"\r\n\r\njson\r\n' in heard.data
    assert b'filename="clip.mp3"' in heard.data
    sent = json.loads(asked.data)
    assert sent["model"] == "my-model" and sent["messages"][1]["content"] == "Chapter one. The fox went out at night."
    service.calls.clear()
    service.replies = [{"text": "Oh no"}]
    assert ask(service).json() == {"title": ""} and len(service.calls) == 1


@needs_ffmpeg
def test_the_picture_key_listens_when_the_text_service_cannot(service):
    ai.save_settings("anthropic", "", "", True, "", "sk-ant-secret", False)
    assert plan(service).json()["canName"] is False
    with get_db() as db:
        db.execute("UPDATE ai_settings SET image_provider = 'openai', image_key_enc = ?", (ai.encrypt_key("sk-picture-secret"),))
    assert plan(service).json()["canName"] is True
    service.replies = [{"text": "Once upon a time there was a fox."}, chat("A Fox")]
    assert ask(service).json() == {"title": "A Fox"}
    assert [c.get_header("Authorization") for c in service.calls] == ["Bearer sk-picture-secret"] * 2
    assert all(c.full_url.startswith(ai.BASE_URLS["openai"]) for c in service.calls)
    assert json.loads(service.calls[1].data)["model"] == ai.DEFAULT_MODELS["openai"]


@needs_ffmpeg
@pytest.mark.parametrize("provider", ["openai", "gemini"])
def test_naming_errors(service, monkeypatch, provider):
    ai.save_settings(provider, "", "", False, "", "sk-test-secret", False)
    service.replies = [urllib.error.HTTPError("u", 401, "no", {}, io.BytesIO(b"bad key sk-test-secret"))]
    r = ask(service)
    assert r.status_code == 502 and "sk-test-secret" not in r.text and "accept the API key" in r.text
    service.replies = [["not", "an", "object"]]
    assert ask(service).status_code == 502
    assert not list(service.clips.iterdir())
    service.calls.clear()
    for start, end in ((-1, 4), (4, 4), (5, 4), (0, 9)):
        assert ask(service, start, end).status_code == 400, (start, end)
    for raw in ('{"start": NaN, "end": 4}', '{"start": 0, "end": Infinity}'):
        r = service.post(f"{service.url}/tracks/{service.tid}/name", content=raw, headers={**ROOT(), "Content-Type": "application/json"})
        assert r.status_code == 400, raw
    assert service.post(f"{service.url}/tracks/nope/name", json={"start": 0, "end": 4}, headers=ROOT()).status_code == 404
    assert ask(service, headers=A()).status_code in (403, 404)  # not the parent's draft
    assert audio_names._busy.acquire(blocking=False)
    try:
        r = ask(service)
        assert r.status_code == 429 and r.json()["detail"] == "Another track is being named. Try again in a moment."
    finally:
        audio_names._busy.release()
    monkeypatch.setattr(audio_names, "NAMES_PER_HOUR", len(ratelimit._attempts["track-name"]))
    assert ask(service).status_code == 429
    assert not service.calls and not list(service.clips.iterdir())
    monkeypatch.setattr(audio_prep, "available", lambda: False)
    assert ask(service).status_code == 503


@needs_ffmpeg
def test_only_the_start_of_a_long_part_is_cut(service, monkeypatch):
    cut = []
    real = audio_prep.speech_clip
    monkeypatch.setattr(audio_names, "MAX_CLIP_SECONDS", 2)
    monkeypatch.setattr(audio_prep, "speech_clip", lambda path, dst, start, end: (cut.append((start, end)), real(path, dst, start, end)))
    ai.save_settings("gemini", "", "", False, "", "g-test-secret", False)
    service.replies = [gemini("Night")]
    assert ask(service, 1, 8).json() == {"title": "Night"}
    assert cut == [(1, 3)]


# ---------------------------------------------------------------------------
# Rearranging the tracks of the card
# ---------------------------------------------------------------------------


def planned(name, track, start, end, piece):
    return {"name": name, "trackId": track, "from": start, "to": end, "piece": piece}


PLANNED = [
    planned("A", "a", 0.0, 5.0, False),
    planned("b1", "b", 0.0, 1.0, True),
    planned("b2", "b", 1.0, 3.0, True),
    planned("b3", "b", 3.0, 6.0, True),
    planned("C", "c", 0.0, 4.0, False),
]
REFS = {o["name"]: {"trackId": o["trackId"], "start": o["from"], "end": o["to"]} for o in PLANNED}
OLD_CUT = {"trackId": "b", "start": 0.0, "end": 2.5}  # from an earlier split of b


@pytest.mark.parametrize(
    "order, expected",
    [
        (None, "A b1 b2 b3 C"),
        ([], "A b1 b2 b3 C"),
        (["b2", "A", "b1", "b3", "C"], "b2 A b1 b3 C"),
        (["C", "b3"], "A b1 b2 C b3"),
        (["C", OLD_CUT, "A"], "C A b1 b2 b3"),
        (["C", "C", {"trackId": "zz", "start": 0, "end": 1}, "b3", "b3"], "A b1 b2 C b3"),
        # A whole file is named by its id alone; a piece needs both ends within 0.05 s.
        ([{"trackId": "c", "start": 7, "end": 9}, "A"], "C A b1 b2 b3"),
        ([{"trackId": "b", "start": 3.04, "end": 5.96}, "A", "C"], "b3 A b1 b2 C"),
        ([{"trackId": "b", "start": 3.2, "end": 6.0}, "A", "C"], "A b1 b2 b3 C"),
    ],
)
def test_arrange(order, expected):
    refs = None if order is None else [REFS[r] if isinstance(r, str) else r for r in order]
    assert " ".join(o["name"] for o in cards_create.arrange(PLANNED, refs)) == expected


@needs_ffmpeg
def test_order_is_checked(split):
    ref = {"trackId": split.tid, "start": 0, "end": 4}
    for order in (None, []):
        r = split.post(f"{split.url}/plan", json={"tracks": [{"id": split.tid}], "splitChapters": True, "order": order}, headers=ROOT())
        assert [t["title"] for t in r.json()["tracks"]] == ["Dragon", "Part 2"]
    for bad in ([ref] * 501, [{**ref, "trackId": "x" * 41}], [{"trackId": split.tid, "start": 0}]):
        r = split.post(f"{split.url}/plan", json={"tracks": [{"id": split.tid}], "order": bad}, headers=ROOT())
        assert r.status_code == 422
        made = split.post(f"{split.url}/make", json=body([{"id": split.tid}], order=bad), headers=ROOT())
        assert made.status_code == 422


@needs_ffmpeg
def test_a_piece_moved_between_other_files(env, monkeypatch, tmp_path):  # noqa: F811
    monkeypatch.setattr(icon_store, "ensure_library", lambda db, cards: None)
    library([("red", "x", "Dragon"), ("orange", "x", "Fox")])
    files = []
    for name, seconds, chapters in (
        ("1.m4b", 4, None), ("2.m4b", 6, [("Dragon", 0, 1), ("Two", 1, 3), ("Three", 3, 6)]), ("3.m4b", 5, None),
    ):
        files.append((name, make_audio(env.tmp / name, seconds, "m4a", chapters=chapters), "audio/mp4"))
    view = upload(env, files).json()
    one, book, last = view["tracks"]
    url = f"/api/admin/cards/drafts/{view['draftId']}"
    cuts = [{"trackId": book["id"], "start": c["start"], "end": c["end"]} for c in book["chapters"]]
    whole = [{"trackId": t["id"], "start": 0, "end": t["duration"]} for t in (one, last)]
    order = [cuts[1], whole[0], cuts[0], whole[1], cuts[2]]
    tracks = [
        {"id": one["id"], "title": "Fox"},
        {"id": book["id"], "split": True, "pieces": [{"start": cuts[2]["start"], "end": cuts[2]["end"], "iconNum": 9}]},
        {"id": last["id"], "title": "Last"},
    ]
    got = env.post(f"{url}/plan", json={"tracks": tracks, "order": order, "autoIcons": True}, headers=ROOT()).json()["tracks"]
    titles = ["Two", "Fox", "Dragon", "Last", "Three"]
    assert [t["title"] for t in got] == titles
    assert [t["icon"] and t["icon"]["id"] for t in got] == [None, FOX, DRAGON, None, None]
    r = env.post(f"{url}/make", json=body(tracks, order=order, autoIcons=True), headers=ROOT())
    assert r.status_code == 201, r.text
    slug = wait(env, r.json()["jobId"])["results"][0]["slug"]
    card = archives.get_card_by_slug(slug)
    root = card_refresh._unpack(archives.ARCHIVES_DIR / card["archiveName"], tmp_path / "unpacked")
    listed = archives.parse_tracks((root / "tracks.txt").read_text(encoding="utf-8"))
    assert [t["title"] for t in listed] == titles
    lengths = [2, 4, 1, 5, 3]
    assert [round(t["duration"]) for t in listed] == lengths
    names = [f"{n:02d} - {title}.mp3" for n, title in enumerate(titles, 1)]
    assert [round(audio_prep.probe(root / "audio_files" / name)["duration"]) for name in names] == lengths
    number = icon_store.number_icon_bytes
    assert card_pictures(slug) == [number(1), png("orange"), png("red"), number(4), number(9)]


@needs_ffmpeg
def test_a_followed_card_keeps_the_arranged_order(pod):  # noqa: F811
    view = draft(pod, result_of(pod, start_import(pod, [1, 2]))["draftId"])
    order = [{"trackId": t["id"], "start": 0, "end": t["duration"]} for t in reversed(view["tracks"])]
    r = pod.post(
        f"/api/admin/cards/drafts/{view['draftId']}/make",
        json={"title": "Tiny Tales", "followPodcast": True, "order": order, "tracks": [{"id": t["id"]} for t in view["tracks"]]},
        headers=ROOT(),
    )
    slug = result_of(pod, r)["slug"]
    episode = {t["title"]: episode_id(int(t["title"].split()[-1])) for t in view["tracks"]}
    with get_db() as db:
        stored = json.loads(card_refresh.get_row(db, slug)["episodes_json"])["episodes"]
    assert [e["id"] for e in stored] == [episode[t["title"]] for t in reversed(view["tracks"])]
    assert [t["title"] for t in archives.get_card_by_slug(slug)["tracks"]] == [t["title"] for t in reversed(view["tracks"])]
    pod.feed = [3, 2, 1]
    assert refresh(pod, slug)["status"] == "refreshed"
