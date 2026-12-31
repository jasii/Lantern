"""Looking up missing ages in the GitHub repository (no network, no waiting)."""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import asyncio
import json
from urllib.parse import unquote

import httpx
import pytest

from backend import age_repo, archives, card_overrides, db, store_ages
from backend.db import get_db
from backend.tests.test_store_ages import NOW, Clock, lookup, one_round, product, row, save

DAY = 86400
SHAS = {0: "a" * 40, 1: "b" * 40}


@pytest.fixture(autouse=True)
def data(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "archives")
    monkeypatch.setattr(archives, "_CARDS", {})
    monkeypatch.setattr(age_repo, "MIN_FOLDERS", 3)
    store_ages._stop.clear()
    age_repo.forget()
    db.init_db()


def add(card_id, slug=None, **meta):
    slug = slug or card_id
    card = {"slug": slug, "card": {"Title": slug, "CardID": card_id, **meta}, "tracks": []}
    archives._CARDS[(str(archives.ARCHIVES_DIR), slug)] = (None, None, card)


def file(*products, locale=None):
    props = {"productOnPage": products[0], "more": list(products[1:])}
    if locale:
        props["layoutProps"] = {"locale": locale}
    return json.dumps({"props": {"pageProps": props}})


def newer(n=0):
    return f"store/{n:064x}.json"


def older(region="us", handle="a-book"):
    return f"store/json/{region}.yotoplay.com,products,{handle}_latest.json"


class GitHub:
    """The repository. `new` and `old` are {card ID: {path: text or Response}}."""

    def __init__(self, new=None, old=None):
        self.cards = (new or {}, old or {})
        self.seen = []
        self.override = lambda url: None

    def __call__(self, request):
        url = str(request.url)
        self.seen.append(url)
        answer = self.override(url)
        if answer is not None:
            return answer
        host, path = request.url.host, unquote(request.url.path)
        assert not host.endswith("yotoplay.com"), f"unexpected storefront request: {url}"
        if url in age_repo.LISTING_URLS:
            i = age_repo.LISTING_URLS.index(url)
            name = "{}" if i == 0 else "[{}]"
            ids = [*self.cards[i], "fill1", "fill2", "fill3"]
            entries = [{"path": name.format(c), "type": "tree", "sha": f"{i}{n:039x}"} for n, c in enumerate(ids)]
            entries.append({"path": "fill1.json", "type": "blob", "sha": "c" * 40})
            return httpx.Response(200, json={"truncated": False, "tree": entries})
        if "/git/trees/" in path:
            sha = path.rsplit("/", 1)[1]
            i, n = int(sha[0]), int(sha[1:], 16)
            files = list(self.cards[i].values())[n]
            return httpx.Response(200, json={"truncated": False, "tree": [{"path": p, "type": "blob", "sha": "d" * 40} for p in files]})
        prefix = "/yack-order/library/main/"
        assert host == "raw.githubusercontent.com" and path.startswith(prefix)
        rest = path[len(prefix):]
        for i, folder in enumerate(("exports/scrubbed/v1/cards/{}/", "cards/[{}]/")):
            for card_id, files in self.cards[i].items():
                if rest.startswith(folder.format(card_id)):
                    found = files.get(rest[len(folder.format(card_id)):])
                    if found is not None:
                        return found if isinstance(found, httpx.Response) else httpx.Response(200, text=found)
        return httpx.Response(404)

    def count(self, part):
        return sum(part in url for url in self.seen)


def lookups(card_id):
    found = store_ages._lookups().get(card_id)
    return dict(found) if found else None


def stores(card_id):
    with get_db() as conn:
        return {r["store"] for r in conn.execute("SELECT store FROM store_age_products WHERE card_id = ?", (card_id,))}


def test_newer_file_is_read_and_the_older_one_left(capsys):
    add("abCde")
    hub = GitHub({"abCde": {newer(): file(product("mine"), locale="en_GB")}}, {"abCde": {older(): file(product("old", (9, 9)))}})
    clock = Clock()
    assert one_round(hub, clock) == store_ages.MAX_WAIT_SECONDS
    assert lookup("abCde") == {"abCde": "3-5"} and stores("abCde") == {"uk"}
    assert len(hub.seen) == 4 and clock.slept == [4.0] * 3
    assert not hub.count("yotoplay.com/collections")
    out = capsys.readouterr().out
    assert "1 ages learned" in out and "yoto" not in out.lower()


def test_older_file_only_with_quoting_and_region_order():
    add("abCde")
    files = {
        older("fr"): file(product("fr", (1, 1))),
        older("uk", "tom's book, part (1)"): file(product("uk", (4, 6))),
        "store/json/us.yotoplay.com,products,a-book_2024.json": file(product("dated", (9, 9))),
        "../escape.json": file(product("odd", (9, 9))),
    }
    hub = GitHub(old={"abCde": files})
    one_round(hub)
    assert lookup("abCde") == {"abCde": "4-6"} and stores("abCde") == {"uk"}
    raw = [u for u in hub.seen if "raw.githubusercontent" in u]
    assert len(raw) == 1 and "cards/%5BabCde%5D/store/json/uk.yotoplay.com%2Cproducts%2C" in raw[0]


def test_older_is_tried_when_newer_has_no_usable_age():
    add("abCde")
    hub = GitHub({"abCde": {newer(): file(product("mine", None))}}, {"abCde": {older("au"): file(product("old", (7, 9)))}})
    one_round(hub)
    assert lookup("abCde") == {"abCde": "7-9"} and stores("abCde") == {"au"}


def test_reading_goes_on_past_a_bundle_and_stops_at_a_single_product():
    add("abCde")
    bundle = file(product("set", (1, 9), ("abCde", "sib01"), "bundle"))
    hub = GitHub({"abCde": {newer(0): bundle, newer(1): file(product("mine", (3, 5))), newer(2): file(product("never", (9, 9)))}})
    one_round(hub)
    assert lookup("abCde", "sib01") == {"abCde": "3-5", "sib01": "1-9"}
    assert hub.count("raw.githubusercontent") == 2


def test_only_a_bundle_is_still_used_and_at_most_four_files():
    add("abCde")
    bundle = file(product("set", (1, 9), ("abCde",), "bundle"))
    hub = GitHub({"abCde": {newer(n): bundle for n in range(6)}}, {"abCde": {older(): file(product("old"))}})
    one_round(hub)
    assert lookup("abCde") == {"abCde": "1-9"} and hub.count("raw.githubusercontent") == 4


def test_files_teach_other_cards_but_never_change_known_ages():
    save("us", row("known", card_id="known", low=2, high=2))
    add("abCde")
    add("other")
    text = file(product("mine", ids=("abCde",)), product("x", (8, 9), ("known", "other")))
    hub = GitHub({"abCde": {newer(): text}, "other": {newer(): file(product("never", (1, 1), ("other",)))}})
    one_round(hub)
    assert lookup("abCde", "known", "other") == {"abCde": "3-5", "known": "2", "other": "8-9"}
    assert hub.count("raw.githubusercontent") == 1


def test_card_in_no_listing_sends_nothing_about_it():
    add("Gone1")
    hub = GitHub()
    one_round(hub)
    assert hub.seen == list(age_repo.LISTING_URLS)
    assert not hub.count("Gone1")
    state = lookups("Gone1")
    assert state["repo_next"] - state["repo_checked"] == 14 * DAY


def test_nothing_missing_means_no_requests():
    add("abCde", AgeRange="3+")
    save("us", row("a", card_id="known"))
    add("known")
    hub = GitHub()
    assert one_round(hub) == store_ages.MAX_WAIT_SECONDS
    assert hub.seen == []


def test_own_cards_odd_ids_and_admin_ages():
    add("lntAB123"[:8])
    add("absAB123"[:8])
    add("plain", slug="abs-book")
    archives._CARDS[(str(archives.ARCHIVES_DIR), "abs-book")][2]["source"] = "audiobookshelf"
    add("has space")
    add("given", slug="given")
    add("blank", slug="blank", AgeRange="4-5")
    with get_db() as conn:
        card_overrides.set_overrides(conn, "given", {"age": "10+"})
        card_overrides.set_overrides(conn, "blank", {"age": ""})
    assert store_ages._wanted_cards() == []
    add("abCde")
    add("abcde", slug="lower")
    assert store_ages._wanted_cards() == ["abCde", "abcde"]


@pytest.mark.parametrize(
    "status,headers,wait",
    [
        (403, {"x-ratelimit-reset": str(int(NOW) + 1800)}, 1800),
        (429, {"retry-after": "7200"}, 7200),
        (429, {"retry-after": "999999999"}, DAY),
        (403, {"x-ratelimit-reset": "5"}, 60),
    ],
)
def test_refused_card_request_waits_and_stays_due(status, headers, wait):
    add("abCde")
    add("other")
    hub = GitHub({"abCde": {newer(): file(product("mine"))}, "other": {newer(): file(product("o", ids=("other",)))}})
    hub.override = lambda url: httpx.Response(status, headers=headers) if "recursive" in url else None
    clock = Clock()
    assert one_round(hub, clock) == pytest.approx(wait, abs=10)
    assert len(hub.seen) == 3
    assert lookups("abCde")["repo_next"] is None and lookups("abCde")["failures"] == 0 and lookups("other") is None
    hub.override = lambda url: None
    one_round(hub, clock)  # still held back
    assert len(hub.seen) == 3
    clock.now += wait
    one_round(hub, clock)
    assert lookup("abCde", "other") == {"abCde": "3-5", "other": "3-5"}


def test_few_requests_left_stops_the_api():
    add("abCde")
    hub = GitHub({"abCde": {newer(): file(product("mine"))}})
    real = GitHub.__call__

    def handler(request):
        res = real(hub, request)
        if str(request.url) == age_repo.LISTING_URLS[1]:
            res.headers["x-ratelimit-remaining"] = "5"
            res.headers["x-ratelimit-reset"] = str(int(NOW) + 900)
        return res

    assert one_round(handler) == pytest.approx(900, abs=10)
    assert len(hub.seen) == 2 and lookups("abCde") is None


@pytest.mark.parametrize(
    "answer",
    [
        httpx.Response(200, json={"truncated": True, "tree": []}),
        httpx.Response(200, json={"truncated": False, "tree": [{"path": "abCde", "type": "tree", "sha": "a" * 40}]}),
        httpx.Response(200, text="{oops"),
        httpx.Response(200, text="[" * 100000),
        httpx.Response(302, headers={"location": "https://example.com/x"}),
        httpx.Response(500),
    ],
    ids=["truncated", "small", "bad-json", "deep", "redirect", "500"],
)
def test_bad_listing_is_a_failure_not_an_empty_list(answer):
    add("abCde")
    hub = GitHub()
    hub.override = lambda url: answer if url in age_repo.LISTING_URLS else None
    one_round(hub)
    assert hub.seen == [age_repo.LISTING_URLS[0]] and lookups("abCde") is None
    with get_db() as conn:
        state = dict(conn.execute("SELECT * FROM store_age_pages").fetchone())
    assert state["failures"] == 1 and state["next_try"] == NOW + 3600 and state["error"]


@pytest.mark.parametrize(
    "broken",
    [
        httpx.Response(404),
        httpx.Response(200, text="{oops"),
        httpx.Response(200, text="x" * 2000),
        httpx.Response(302, headers={"location": "https://example.com/x"}),
    ],
    ids=["missing", "bad-json", "too-large", "redirect"],
)
def test_unreadable_card_backs_off_then_waits_for_retry(broken, monkeypatch, capsys):
    monkeypatch.setattr(age_repo, "MAX_FILE_BYTES", 1000)
    add("abCde")
    hub = GitHub({"abCde": {newer(): broken}})
    clock = Clock()
    for failures, delay in ((1, 3600), (2, 6 * 3600)):
        one_round(hub, clock)
        state = lookups("abCde")
        assert state["failures"] == failures and state["repo_checked"] is None
        assert state["repo_next"] - clock.now == pytest.approx(delay, abs=10)
        clock.now = state["repo_next"]
    one_round(hub, clock)
    state = lookups("abCde")
    assert state["repo_checked"] is not None and state["repo_next"] - state["repo_checked"] == 14 * DAY
    assert "example.com" not in "".join(hub.seen) and "card abCde could not be read" in capsys.readouterr().out


def test_a_bad_file_does_not_hide_a_good_one():
    add("abCde")
    hub = GitHub({"abCde": {newer(0): "{oops", newer(1): file(product("mine"))}})
    one_round(hub)
    assert lookup("abCde") == {"abCde": "3-5"} and lookups("abCde")["failures"] == 0


def test_nothing_there_is_retried_after_14_days():
    add("abCde")
    hub = GitHub({"abCde": {newer(): file(product("mine", None))}})
    clock = Clock()
    one_round(hub, clock)
    assert hub.count("recursive") == 1
    clock.now += 13 * DAY
    one_round(hub, clock)
    assert hub.count("recursive") == 1
    clock.now += 2 * DAY
    one_round(hub, clock)
    assert hub.count("recursive") == 2


def test_listing_is_reused_for_a_day():
    add("Gone1")
    hub = GitHub()
    clock = Clock()
    one_round(hub, clock)
    add("Gone2")
    clock.now += 3600 * 5
    one_round(hub, clock)
    assert hub.count("main:") == 2 and lookups("Gone2")["repo_checked"] is not None
    add("Gone3")
    clock.now += DAY
    one_round(hub, clock)
    assert hub.count("main:") == 4


def test_stop_ends_the_round():
    add("abCde")
    hub = GitHub()

    def stop(url):
        store_ages.stop()

    hub.override = stop
    one_round(hub)
    assert len(hub.seen) == 1


def test_off_means_no_requests(monkeypatch):
    add("abCde")
    monkeypatch.setattr(store_ages, "STORE_AGES", False)
    hub = GitHub()

    async def go():
        async with httpx.AsyncClient(transport=httpx.MockTransport(hub)) as client:
            await store_ages.run(client)

    asyncio.run(go())
    assert hub.seen == []


def test_indexed_cards_come_from_the_current_archives_folder():
    add("abCde")
    archives._CARDS[("/elsewhere", "x")] = (None, None, {"slug": "x"})
    assert [c["slug"] for c in archives.indexed_cards()] == ["abCde"]
