"""Pictures from track names: matching, who sees which icons, making a card with them, drawing (fake provider) and refresh.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_card_icons.py
"""
import io
import os
import time

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from PIL import Image

from backend import ai, archives, icon_store, image_gen, routes_card_icons, routes_icons
from backend.db import get_db
from backend.tests import test_podcasts
from backend.tests.test_abs_cards import A, ROOT
from backend.tests.test_cards_create import make_audio, needs_ffmpeg
from backend.tests.test_podcasts import draft, made_card, make, pod, refresh, result_of, start_import  # noqa: F401
from backend.tests.test_sources import client  # noqa: F401 (fixture)


def png(colour):
    out = io.BytesIO()
    Image.new("RGB", (16, 16), colour).save(out, "PNG")
    return out.getvalue()


DRAGON, FOX, ANY, HIDDEN = (icon_store.hashlib.sha256(png(c)).hexdigest()[:32] for c in ("red", "orange", "grey", "blue"))


def library(rows):
    """Puts (colour, slug, title) rows in the icon library."""
    with get_db() as db:
        for n, (colour, slug, title) in enumerate(rows):
            db.execute(
                "INSERT INTO icon_library (icon_id, card_slug, track_num, title) VALUES (?, ?, ?, ?)",
                (icon_store.store_png(png(colour)), slug, n, title),
            )
    icon_store._indexes.clear()


def matched(titles, **kwargs):
    with get_db() as db:
        return icon_store.match(db, titles, **kwargs)


def test_matching(client):  # noqa: F811
    number = icon_store.number_icon_bytes(1)
    library(
        [("red", "a", "The Dragon's Cave"), ("orange", "a", "Foxes"), ("grey", "a", "Zebra"), ("grey", "a", "Rocket"),
         ("grey", "a", "Pirate"), ("grey", "a", "Castle"), ("grey", "a", "Moon"), ("grey", "a", "Chapter 1")]
        + [("green", "b", f"Night garden {w}") for w in ("apple", "bread", "cloud", "drum", "egg", "frog")]
    )
    with get_db() as db:
        db.execute("INSERT INTO icon_library VALUES (?, 'n', 1, 'Unicorn')", (icon_store.number_icon_id(1),))
    assert number
    assert matched(["DRAGONS!", "a fox", "Drágon", "Chapter 1", "The story of the end", "", "Unicorn", "Submarine"]) == [
        DRAGON, FOX, DRAGON, None, None, None, None, None,
    ]
    # "garden" is in more titles than a telling word is, and a picture used for many names does not match one of them
    assert matched(["The garden", "Zebra crossing"]) == [None, None]
    assert matched(["Rocket"]) == [ANY]  # the very same title wins, whatever else the picture was used for
    library([("blue", "c", "Dragon")])
    assert matched(["Dragon", "Dragon"]) == [HIDDEN, DRAGON]  # exact first, then not the same one twice
    assert matched(["Dragon"], used={HIDDEN}) == [DRAGON]
    assert matched(["Dragon", "Fox"], slugs={"a"}) == [DRAGON, FOX]
    assert matched(["Dragon"], slugs=set()) == [None]


def test_matching_is_quick(client):  # noqa: F811
    words = [a + b + c for a in "bcdfg" for b in "aeiou" for c in "klmnprstvz"]
    with get_db() as db:
        db.executemany(
            "INSERT INTO icon_library VALUES (?, ?, ?, ?)",
            [(f"{n % 4000:032x}", "a", n, f"{words[n % 250]} {words[(n * 7) % 241]} {words[(n // 3) % 199]}") for n in range(15000)],
        )
    icon_store._indexes.clear()
    titles = [f"{words[n % 250]} and {words[(n * 3) % 250]}" for n in range(200)]
    matched(titles)  # builds the index
    start = time.perf_counter()
    matched(titles)
    assert time.perf_counter() - start < 0.3


@pytest.fixture()
def icons(pod, monkeypatch):  # noqa: F811
    pod.app.include_router(routes_card_icons.router)
    pod.app.include_router(routes_icons.router)
    monkeypatch.setattr(icon_store, "ensure_library", lambda db, cards: None)
    return pod


def see(monkeypatch, *slugs):
    """What a parent's CardFilter lets through."""

    class Only:
        def __init__(self, user):
            pass

        def apply(self, cards):
            return [{"slug": s} for s in slugs]

    monkeypatch.setattr(routes_card_icons, "CardFilter", Only)


def test_a_family_only_gets_icons_from_cards_it_sees(icons, monkeypatch):
    with get_db() as db:
        db.execute("UPDATE households SET add_cards = 'ask'")
    library([("red", "mine", "Dragon"), ("blue", "theirs", "Secret volcano"), ("blue", "theirs", "Dragon")])
    see(monkeypatch, "mine")
    listed = icons.get("/api/admin/cards/icons", headers=A()).json()
    assert [i["id"] for i in listed["items"]] == [DRAGON] and listed["total"] == 1 and listed["canDraw"] is False
    assert icons.get("/api/admin/cards/icons?q=volcano", headers=A()).json()["items"] == []
    r = icons.post("/api/admin/cards/icons/match", json={"titles": ["Volcano", "Dragon"]}, headers=A())
    assert r.json() == {"icons": [None, {"id": DRAGON, "url": f"/api/icons/{DRAGON}.png"}]}
    everything = icons.get("/api/admin/cards/icons", headers=ROOT()).json()
    assert {i["id"] for i in everything["items"]} == {DRAGON, HIDDEN}
    r = icons.post("/api/admin/cards/icons/match", json={"titles": ["Volcano"]}, headers=ROOT())
    assert r.json()["icons"][0]["id"] == HIDDEN
    assert icons.post("/api/admin/cards/icons/match", json={"titles": ["x"] * 501}, headers=ROOT()).status_code == 422
    assert icons.post("/api/admin/cards/icons/draw", json={"title": "Dragon"}, headers=A()).status_code == 403


def test_drawing(icons, monkeypatch):
    big = io.BytesIO()
    picture = Image.linear_gradient("L").resize((300, 200)).convert("RGB")
    picture.save(big, "PNG")
    asked = []
    ready = {"provider": "openai", "model": "", "style": "s", "api_key": "sk-secret", "borrowed_key": False}
    monkeypatch.setattr(image_gen, "load_image_settings", lambda: ready)
    monkeypatch.setattr(image_gen, "_call_openai", lambda s, prompt, square: asked.append((prompt, square)) or big.getvalue())
    assert icons.get("/api/admin/cards/icons", headers=ROOT()).json()["canDraw"] is True
    r = icons.post("/api/admin/cards/icons/draw", json={"title": "A  red dragon"}, headers=ROOT())
    assert r.status_code == 200, r.text
    with Image.open(icon_store.icon_path(r.json()["id"])) as img:
        assert img.size == (16, 16) and len(img.convert("RGB").getcolors()) <= 16
    assert asked[0][1] is True and "A red dragon" in asked[0][0]

    def fail(s, prompt, square):
        raise ai.AIError("bad key sk-secret")

    monkeypatch.setattr(image_gen, "_call_openai", fail)
    r = icons.post("/api/admin/cards/icons/draw", json={"title": "x"}, headers=ROOT())
    assert r.status_code == 502 and "sk-secret" not in r.text
    monkeypatch.setattr(image_gen, "load_image_settings", lambda: {**ready, "provider": ""})
    assert icons.post("/api/admin/cards/icons/draw", json={"title": "x"}, headers=ROOT()).status_code == 400
    assert icons.post("/api/admin/cards/icons/draw", json={"title": " "}, headers=ROOT()).status_code == 400


def card_pictures(slug):
    out = []
    for n in range(1, len(archives.get_card_by_slug(slug)["tracks"]) + 1):
        url = archives.get_card_by_slug(slug)["tracks"][n - 1]["iconUrl"]
        out.append(icon_store._icon_file(url).read_bytes())
    return out


@needs_ffmpeg
def test_make_with_chosen_and_matched_pictures_and_split(icons):
    library([("red", "x", "Dragon"), ("orange", "x", "Fox")])
    made = result_of(icons, start_import(icons, [1, 2]))
    view = draft(icons, made["draftId"])
    chapters = make_audio(icons.tmp / "book.m4b", seconds=8, fmt="ipod", chapters=[("Dragon", 0, 4), ("Fox", 4, 8)])
    view = icons.post(
        f"/api/admin/cards/drafts/{view['draftId']}/files", files=[("files", ("book.m4b", chapters, "audio/mp4"))], headers=ROOT()
    ).json()
    one, two, book = [t["id"] for t in view["tracks"]]

    def post(tracks, auto):
        return icons.post(
            f"/api/admin/cards/drafts/{view['draftId']}/make",
            json={"title": "Pictures", "tracks": tracks, "autoIcons": auto, "splitChapters": True}, headers=ROOT(),
        )

    both = post([{"id": one, "iconId": FOX, "iconNum": 3}], True)
    assert both.status_code == 400
    unknown = post([{"id": one, "iconId": "0" * 32}], False)
    assert unknown.status_code == 400 and unknown.json()["detail"] == "That icon is no longer available"
    tracks = [
        {"id": one, "title": "Fox", "iconNum": 9},
        {"id": two, "title": "Nothing alike", "iconId": DRAGON},
        {"id": book, "iconId": DRAGON},
        {"id": book, "title": "Fox again", "split": False},
    ]
    result = result_of(icons, post(tracks, True))
    assert result["status"] == "created", result
    number = icon_store.number_icon_bytes
    # number chosen, picture chosen, two split pieces matched by their chapter titles, the whole file by its title
    assert card_pictures(result["slug"]) == [number(9), png("red"), png("red"), png("orange"), png("orange")]


@needs_ffmpeg
def test_without_auto_icons_and_refresh_remembers_them(icons, monkeypatch):
    feed = test_podcasts.rss
    monkeypatch.setattr(test_podcasts, "rss", lambda *n: feed(*n).replace(b"Episode 3", b"Volcano"))
    library([("red", "x", "Episode Dragon"), ("orange", "x", "Fox")])
    icons.feed = [2, 1]
    made = result_of(icons, start_import(icons, [1, 2]))
    view = draft(icons, made["draftId"])
    ids = [t["id"] for t in view["tracks"]]
    plain = result_of(icons, make(icons, view, follow=False, tracks=[{"id": ids[0], "title": "Fox"}]))
    assert card_pictures(plain["slug"]) == [icon_store.number_icon_bytes(1)]

    made = result_of(icons, start_import(icons, [1, 2]))
    view = draft(icons, made["draftId"])
    ids = [t["id"] for t in view["tracks"]]
    body = {"title": "Followed", "followPodcast": True, "autoIcons": True,
            "tracks": [{"id": ids[0], "title": "Fox"}, {"id": ids[1], "title": "Quiet"}]}
    r = icons.post(f"/api/admin/cards/drafts/{view['draftId']}/make", json=body, headers=ROOT())
    slug = result_of(icons, r)["slug"]
    number = icon_store.number_icon_bytes
    assert card_pictures(slug) == [png("orange"), number(2)]
    library([("blue", "y", "Volcano"), ("grey", "y", "Quiet")])
    icons.feed = [4, 3, 2, 1]
    assert refresh(icons, slug)["status"] == "refreshed"
    # The newest two episodes: 3 matched by its title, 4 has no match and takes the number of its place.
    assert card_pictures(slug) == [png("blue"), number(2)]


@needs_ffmpeg
def test_separate_carries_the_switch(icons):
    def separated(**kwargs):
        made = result_of(icons, start_import(icons, [1, 2]))
        r = icons.post(f"/api/admin/cards/drafts/{made['draftId']}/separate", headers=ROOT(), **kwargs)
        assert r.status_code == 201, r.text
        return [draft(icons, i)["prefill"] for i in r.json()["drafts"]]

    assert [p["autoIcons"] for p in separated(json={"autoIcons": True})] == [True, True]
    for kwargs in ({}, {"json": {}}, {"json": {"autoIcons": False}}):
        assert all("autoIcons" not in p and p["title"] for p in separated(**kwargs))


def fresh(rows):
    with get_db() as db:
        db.execute("DELETE FROM icon_library")
    library(rows)


def test_titles_that_say_nothing(client):  # noqa: F811
    empty = ["Chapter 4", "Cap07", "Question 2", "Intro", "Capítulo 3", "Créditos", "The End", "Quiz", "Answer 5", "Outro",
             "Glossary", "Foreword", "Kapitel 2", "Chapitre 8"]
    fresh([("grey", "a", t) for t in empty])
    assert matched(empty) == [None] * len(empty)
    # they do not thin out the titles that do say something
    fresh([("red", "a", t) for t in ["Otto and the Walrus", "Walrus Waltz", "Chapter 1", "Intro", "Cap09", "Quiz", "Outro", "Créditos"]])
    assert matched(["The walrus"]) == [DRAGON]


def test_long_titles_agreement_and_weak_words(client):  # noqa: F811
    fresh([("red", "a", "Lanterns, biscuits and one soggy walrus")])
    assert matched(["Walrus"]) == [None]
    assert matched(["Soggy walrus"]) == [DRAGON]
    fresh([("red", "a", "Lanterns, biscuits and one soggy walrus"), ("orange", "a", "Walrus Waltz")])
    assert matched(["Walrus", "Walrus"]) == [FOX, FOX]  # never the long title, even to avoid a repeat
    fresh([("red", "a", "Walrus"), ("orange", "a", "Walrus Waltz"), ("orange", "a", "Sleepy Walrus")])
    assert matched(["The walrus picnic"]) == [FOX]  # two titles agree
    fresh([("red", "a", "Great Big World"), ("orange", "a", "Mrs Time")])
    assert matched(["A great day", "Big world time", "Mrs Good"]) == [None, None, None]


def test_whole_tracks_are_matched_before_split_pieces(client, monkeypatch):  # noqa: F811
    fresh([("red", "a", "Walrus"), ("orange", "a", "Walrus Waltz")])
    monkeypatch.setattr(icon_store, "ensure_library", lambda db, cards: None)
    root = {"server_admin": True}
    titles = ["Walrus", "Walrus", "Walrus"]
    assert routes_card_icons.match_titles(root, titles) == [DRAGON, FOX, DRAGON]
    assert routes_card_icons.match_titles(root, titles, [True, True, False]) == [FOX, DRAGON, DRAGON]
    assert routes_card_icons.match_titles(root, ["Walrus"], [True], {DRAGON}) == [FOX]
