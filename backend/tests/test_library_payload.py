"""The size of the library list: server-only fields left out, and gzip on that one answer.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_library_payload.py
"""
import copy
import gzip
import json
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest

from backend import routes_library
from backend.compressed_json import accepts_gzip
from backend.db import get_db
from backend.tests.test_abs_cards import A, ROOT, env  # noqa: F401  (env is a fixture)


def track(num):
    return {
        "num": num,
        "title": f"Song {num}",
        "duration": 100.0,
        "audioUrl": f"/api/audio/x/{num}",
        "iconUrl": "/cache/x/icon.png",
        "audioMember": f"x/{num}.m4a",
        "audioFileName": f"{num}.m4a",
        "bytes": 5,
        "sha256": "ab" * 32,
    }


def card(slug, title, tracks, chapters):
    return {
        "slug": slug,
        "archiveName": f"{slug}.7z",
        "archiveSize": 7,
        "downloadUrl": "",
        "cacheRoot": slug,
        "card": {"Title": title},
        "tracks": tracks,
        "chapters": chapters,
        "manifest": {"files": {"card.txt": {}}},
        "raw": {"card": "Title: Café"},
    }


CARDS = [
    card("plain", "Café", [track(1), track(2)], []),
    card("split", "Zebra", [track(1)], [{"title": "A", "start": 0, "end": 40}, {"title": "B", "start": 40, "end": 100}]),
]


@pytest.fixture()
def client(env, monkeypatch):
    cards = copy.deepcopy(CARDS)
    monkeypatch.setattr(routes_library, "build_library", lambda: cards)
    monkeypatch.setattr(routes_library, "get_card_by_slug", lambda slug: next((c for c in cards if c["slug"] == slug), None))
    with get_db() as conn:
        for c in cards:
            conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hA', ?, 0)", (c["slug"],))
    yield env
    assert cards == CARDS  # trimming works on copies


def get(client, encoding, query=""):
    """The response and its body as sent, before the client undoes any compression."""
    with client.stream("GET", f"/api/library{query}", headers={**ROOT(), "Accept-Encoding": encoding}) as r:
        assert r.status_code == 200
        return r, b"".join(r.iter_raw())


@pytest.mark.parametrize("query", ["", "?chapters=1"])
def test_server_only_fields_are_left_out(client, query):
    cards = json.loads(get(client, "identity", query)[1])["cards"]
    assert [c["slug"] for c in cards] == ["plain", "split"]
    assert len(cards[1]["tracks"]) == (2 if query else 1)
    for c in cards:
        assert not routes_library.CARD_UNLISTED & c.keys()
        assert {"slug", "archiveName", "archiveSize", "downloadUrl", "card", "tracks", "chapters", "totalDuration", "stats"} <= c.keys()
        for t in c["tracks"]:
            assert not routes_library.TRACK_UNLISTED & t.keys()
            assert {"num", "title", "duration", "audioUrl", "iconUrl"} <= t.keys()


def test_gzip_only_when_asked(client):
    plain, body = get(client, "identity")
    assert "content-encoding" not in plain.headers and plain.headers["vary"] == "Accept-Encoding"
    assert plain.headers["content-type"] == "application/json" and "Café".encode() in body
    packed, sent = get(client, "br, gzip;q=0.8")
    assert packed.headers["content-encoding"] == "gzip" and packed.headers["vary"] == "Accept-Encoding"
    assert int(packed.headers["content-length"]) == len(sent)
    assert gzip.decompress(sent) == body
    for refused in ("", "gzip;q=0", "br"):
        r, raw = get(client, refused)
        assert "content-encoding" not in r.headers and raw == body


def test_accept_encoding_header():
    assert accepts_gzip("gzip") and accepts_gzip("GZIP, deflate") and accepts_gzip("*")
    assert not accepts_gzip("") and not accepts_gzip("gzip; q=0.0") and not accepts_gzip("*, gzip;q=0")


def test_card_files_still_carry_manifest_and_raw(client):
    got = client.get("/api/cards/plain/files", headers=ROOT()).json()
    assert got["manifest"] == CARDS[0]["manifest"] and got["raw"] == CARDS[0]["raw"]


def test_nothing_changed_answers_304(client):
    first, _ = get(client, "identity")
    tag = first.headers["etag"]
    assert tag.startswith('W/"') and first.headers["cache-control"] == "private, no-cache"
    assert get(client, "identity")[0].headers["etag"] == get(client, "gzip")[0].headers["etag"] == tag
    for sent in (tag, tag[2:], f'"old", {tag}', "*"):
        r = client.get("/api/library", headers={**ROOT(), "If-None-Match": sent})
        assert r.status_code == 304 and r.content == b"" and r.headers["etag"] == tag
        assert r.headers["vary"] == "Accept-Encoding" and r.headers["cache-control"] == "private, no-cache"
        assert "content-encoding" not in r.headers
    assert client.get("/api/library", headers={**ROOT(), "If-None-Match": 'W/"old"'}).status_code == 200


def test_etag_follows_what_the_person_sees(client):
    def tag(headers=ROOT):
        return client.get("/api/library", headers=headers()).headers["etag"]

    seen = [tag()]
    assert client.post("/api/library/plain/mark-finished", headers=ROOT()).status_code == 200
    seen.append(tag())
    assert client.post("/api/library/split/up-next", headers=ROOT()).status_code == 200
    seen.append(tag())
    routes_library.build_library()[0]["card"]["Title"] = "Edited"  # the fixture's list stands for an edit
    seen.append(tag())
    seen.append(tag(A))
    assert len(set(seen)) == len(seen)
    routes_library.build_library()[0]["card"]["Title"] = "Café"
