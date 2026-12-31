"""Store age lookup: the product-data parser, which age wins, the offline version and the worker (no network, no waiting)."""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import asyncio
import json

import httpx
import pytest

from backend import abs_cards, age_repo, archives, card_overrides, db, offline, store_ages
from backend.db import get_db

NOW = 1_000_000.0


@pytest.fixture(autouse=True)
def data(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "archives")
    monkeypatch.setattr(archives, "_CARDS", {})
    store_ages._stop.clear()
    age_repo.forget()
    db.init_db()
    return tmp_path


def product(handle, ages=(3, 5), ids=("abCde",), kind="single-card"):
    return {
        "handle": handle, "title": handle, "productType": kind, "ageRange": list(ages) if ages else ages,
        "tags": ["language:English", *(f"content-id:{i}" for i in ids)],
    }


def row(handle, card_id="abCde", low=3, high=5, kind="single-card"):
    return {"handle": handle, "card_id": card_id, "title": handle, "product_type": kind, "min_age": low, "max_age": high}


def save(store, *rows):
    with get_db() as conn:
        store_ages.save_page(conn, store, list(rows), NOW)


def lookup(*ids):
    with get_db() as conn:
        return store_ages.ages_for(conn, list(ids))


class Clock:
    def __init__(self):
        self.now = NOW
        self.slept = []

    def __call__(self):
        return self.now

    async def sleep(self, seconds):
        self.slept.append(seconds)
        self.now += seconds


def one_round(handler, clock=None):
    clock = clock or Clock()

    async def go():
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
            return await store_ages.run_round(client, clock.sleep, clock, lambda: 0.5)

    return asyncio.run(go())


def test_parser_reads_products_anywhere_in_the_data():
    data = {"props": {"deep": [{"er": {"products": [product("two", (6, 8), ("aaaa1", "bbbb2"), "bundle")]}}]}}
    rows = store_ages.product_rows(data)
    mine = {r["card_id"]: r for r in rows if r["handle"] == "two"}
    assert set(mine) == {"aaaa1", "bbbb2"}
    assert (mine["aaaa1"]["min_age"], mine["aaaa1"]["max_age"], mine["aaaa1"]["product_type"]) == (6, 8, "bundle")


def test_parser_skips_malformed_products_and_cleans_ages():
    bad = [
        product("none", None), product("both-null", (None, None)), product("backwards", (8, 3)), product("bool", (True, 5)),
        product("float", (3.5, 5)), product("old", (3, 99)), product("short", (3,)), product("bad-id", ids=("a b", "x" * 20)),
        {"handle": 7, "tags": ["content-id:zzzz1"], "ageRange": [1, 2]},
        {"handle": "no-tags", "tags": None, "ageRange": [1, 2]},
        {"handle": "odd-tags", "tags": [None, 3], "ageRange": [1, 2], "productType": None},
    ]
    rows = store_ages.product_rows({"items": [*bad, product("open", (8, None), ("open1",)), product("upto", (None, 4), ("upto1",))]})
    by_id = {r["card_id"]: (r["min_age"], r["max_age"]) for r in rows}
    assert by_id == {"open1": (8, None), "upto1": (0, 4)}


def test_pick_order():
    save("us", row("zz-bundle", low=1, high=1, kind="soft-bundle"))
    save("au", row("au-own", low=2, high=3))
    assert lookup("abCde") == {"abCde": "2-3"}  # not a bundle beats store order and span
    save("uk", row("uk-wide", low=2, high=9), row("uk-open", low=8, high=None))
    assert lookup("abCde") == {"abCde": "2-9"}  # store order, then an open range is the widest
    save("uk", row("uk-b", low=4, high=5), row("uk-a", low=5, high=6))
    assert lookup("abCde") == {"abCde": "5-6"}  # narrowest, then handle
    save("us", row("us-own", low=5, high=5))
    assert lookup("abCde") == {"abCde": "5"}
    save("us", row("x", card_id="open1", low=8, high=None))
    assert lookup("open1") == {"open1": "8+"}


def test_card_ids_are_case_sensitive_and_products_that_leave_keep_their_age():
    save("us", row("a", card_id="abCde"))
    save("us", row("b", card_id="other"))
    assert lookup("abCde", "abcde", "ABCDE") == {"abCde": "3-5"}


def test_apply_does_not_change_its_input_and_survives_missing_tables(tmp_path):
    save("us", row("a"))
    cards = [{"slug": "a", "card": {"CardID": "abCde", "AgeRange": "  "}}, {"slug": "b", "card": {"CardID": "abCde", "AgeRange": "9+"}}, {"slug": "c"}]
    before = json.dumps(cards)
    with get_db() as conn:
        out = store_ages.apply_store_ages(cards, conn)
    assert json.dumps(cards) == before
    assert out[0]["card"]["AgeRange"] == "3-5" and out[0]["ageFromStore"] is True
    assert out[1] is cards[1] and out[2] is cards[2]
    with get_db() as conn:
        conn.execute("DROP TABLE store_age_products")
        assert store_ages.apply_store_ages(cards, conn) == cards


def test_admin_and_archive_age_win_in_the_library(tmp_path, monkeypatch):
    save("us", row("a"), row("b", card_id="owned"))
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "archives")
    monkeypatch.setattr(archives, "CACHE_DIR", tmp_path / "cache")
    cards = [
        {"slug": "one", "card": {"Title": "One", "CardID": "abCde"}, "tracks": []},
        {"slug": "two", "card": {"Title": "Two", "CardID": "owned", "AgeRange": "4-7"}, "tracks": []},
    ]
    monkeypatch.setattr(abs_cards, "load_cards_checked", lambda: ([dict(c) for c in cards], True))

    def ages():
        return {c["slug"]: (c["card"].get("AgeRange"), bool(c.get("ageFromStore"))) for c in archives.build_library()}

    assert ages() == {"one": ("3-5", True), "two": ("4-7", False)}
    with get_db() as conn:
        card_overrides.set_overrides(conn, "one", {"age": "10+"})
    assert ages()["one"] == ("10+", False)
    with get_db() as conn:
        card_overrides.set_overrides(conn, "one", {"age": ""})
    assert ages()["one"] == ("3-5", True)


@pytest.mark.parametrize("original", [{}, {"AgeRange": ""}])
def test_offline_version_ignores_a_store_age(original):
    save("us", row("a"))
    card = {"slug": "one", "card": {"Title": "One", "CardID": "abCde", **original}, "tracks": []}
    with get_db() as conn:
        (filled,) = store_ages.apply_store_ages([card], conn)
    version = offline.manifest_card(card)["version"]
    assert filled["ageFromStore"] and offline.manifest_card(filled)["version"] == version
    admin = {**card, "card": {**card["card"], "AgeRange": "3-5"}}
    assert offline.manifest_card(admin)["version"] != version


def test_worker_survives_an_exception_and_stops(monkeypatch):
    monkeypatch.setattr(store_ages, "STORE_AGES", True)
    calls, slept = [], []

    async def broken(*args):
        calls.append(1)
        raise RuntimeError("boom")

    async def sleep(seconds):
        slept.append(seconds)
        if len(slept) == 3:
            raise asyncio.CancelledError

    monkeypatch.setattr(store_ages, "run_round", broken)
    with pytest.raises(asyncio.CancelledError):
        asyncio.run(store_ages.run(sleep=sleep))
    assert len(calls) == 2
    assert slept == [60.0, 3600.0, 3600.0]


def test_worker_does_nothing_when_off(monkeypatch):
    monkeypatch.setattr(store_ages, "STORE_AGES", False)

    async def sleep(seconds):
        raise AssertionError("should not wait")

    asyncio.run(store_ages.run(sleep=sleep))
