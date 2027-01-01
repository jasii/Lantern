"""NFC card links: a family's own choice of which book a physical card plays.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_nfc_links.py
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import json

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_cards, archives, auth, db, nfc_links, parental, routes_auth, routes_library, routes_nfc, sharing
from backend.db import get_db, hash_secret


def _card(slug, title, card_id):
    return {"slug": slug, "card": {"Title": title, "Author": "Ann", "CardID": card_id}, "archiveName": "", "tracks": []}


CARDS = [_card("a", "Book a", "AAAAA"), _card("b", "Book b", "BBBBB"), _card("c", "Book c", "CCCCC"), _card("d", "Book d", "DDDDD")]


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("pw"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


def bearer(uid, hid):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'parent', household_id=hid)}"}


OA = lambda: bearer("oA", "hA")  # noqa: E731
PA = lambda: bearer("pA", "hA")  # noqa: E731
KID = lambda: bearer("kA", "hA")  # noqa: E731
KID2 = lambda: bearer("kA2", "hA")  # noqa: E731
OB = lambda: bearer("oB", "hB")  # noqa: E731
KB = lambda: bearer("kB", "hB")  # noqa: E731


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        add_user(conn, "root", "root", "admin", "9999", server_admin=True)
        for hid in ("hA", "hB"):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, 'root', 0)", (hid, hid))
        for uid, name, role, pin in (
            ("oA", "ownerA", "parent", "1111"), ("pA", "parentA", "parent", "2222"), ("kA", "Bo", "kid", None),
            ("kA2", "Al", "kid", None), ("oB", "ownerB", "parent", "5555"), ("kB", "kidB", "kid", None),
        ):
            add_user(conn, uid, name, role, pin)
        for hid, uid, role in (
            ("hA", "oA", "owner"), ("hA", "pA", "parent"), ("hA", "kA", "kid"), ("hA", "kA2", "kid"),
            ("hB", "oB", "owner"), ("hB", "kB", "kid"),
        ):
            join(conn, hid, uid, role)
        conn.execute("UPDATE households SET owner_id = 'oA' WHERE id = 'hA'")
        conn.execute("UPDATE households SET owner_id = 'oB' WHERE id = 'hB'")
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")
        sharing.share_cards(conn, ["hA"], ["a", "b", "c"])
        # Family B only has books b and d.
        sharing.share_cards(conn, ["hB"], ["b", "d"])
    lib = lambda: [dict(c) for c in CARDS]  # noqa: E731
    for mod in (archives, routes_library):
        monkeypatch.setattr(mod, "build_library", lib)
    app = FastAPI()
    app.add_exception_handler(parental.RestBlocked, parental.rest_blocked_handler)
    for r in (routes_auth.router, routes_nfc.router):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def link(client, card_id, slug, who=OA):
    return client.put(f"/api/nfc/links/{card_id}", json={"slug": slug}, headers=who())


def relink(client, allow, who=OA):
    return client.put("/api/nfc/relink", json={"allow": allow}, headers=who())


def shelf(kid, slugs):
    with get_db() as conn:
        conn.execute("UPDATE users SET curated = 1 WHERE id = ?", (kid,))
        parental.set_shelf(conn, kid, slugs)


def child_links(client, who=KID):
    return client.get("/api/nfc/links", headers=who()).json()


def test_an_adult_links_lists_and_removes_a_card(client):
    out = link(client, "ZZZZZ", "a")
    assert out.status_code == 200
    body = out.json()
    assert body["adult"] is True and body["allowRelink"] is False
    assert [(x["cardId"], x["slug"], x["title"]) for x in body["links"]] == [("ZZZZZ", "a", "Book a")]
    # Another adult of the same family sees and changes it.
    assert client.get("/api/nfc/links", headers=PA()).json()["links"][0]["cardId"] == "ZZZZZ"
    assert link(client, "ZZZZZ", "c", who=PA).json()["links"][0]["slug"] == "c"
    assert client.delete("/api/nfc/links/ZZZZZ", headers=PA()).json()["links"] == []
    assert client.delete("/api/nfc/links/ZZZZZ", headers=PA()).status_code == 404


def test_signed_out_is_refused(client):
    assert client.get("/api/nfc/links").status_code == 401
    assert client.put("/api/nfc/links/ZZZZZ", json={"slug": "a"}).status_code == 401
    assert client.delete("/api/nfc/links/ZZZZZ").status_code == 401
    assert client.put("/api/nfc/relink", json={"allow": True}).status_code == 401


def test_families_are_isolated(client):
    link(client, "ZZZZZ", "a")
    assert client.get("/api/nfc/links", headers=OB()).json()["links"] == []
    assert child_links(client, KB)["links"] == []
    assert client.delete("/api/nfc/links/ZZZZZ", headers=OB()).status_code == 404
    assert len(client.get("/api/nfc/links", headers=OA()).json()["links"]) == 1
    # The same card ID in two families links to two different books.
    assert link(client, "ZZZZZ", "b", who=OB).status_code == 200
    assert client.get("/api/nfc/links", headers=OA()).json()["links"][0]["slug"] == "a"
    assert client.get("/api/nfc/links", headers=OB()).json()["links"][0]["slug"] == "b"
    # Family B's switch and cap are its own.
    assert relink(client, True, who=OB).json()["allowRelink"] is True
    assert client.get("/api/nfc/links", headers=OA()).json()["allowRelink"] is False
    assert client.get("/api/nfc/links", headers=OA()).json()["links"][0]["slug"] == "a"


def test_a_child_can_not_write_or_toggle(client):
    assert link(client, "ZZZZZ", "a", who=KID).status_code == 403
    assert relink(client, True, who=KID).status_code == 403
    link(client, "ZZZZZ", "a")
    assert client.delete("/api/nfc/links/ZZZZZ", headers=KID()).status_code == 403
    assert client.get("/api/nfc/links", headers=OA()).json()["links"][0]["slug"] == "a"


def test_a_child_gets_only_the_links_they_may_open(client):
    link(client, "ZZZZZ", "a")
    link(client, "YYYYY", "b")
    body = child_links(client)
    assert body["adult"] is False and "allowRelink" not in body
    assert sorted((x["cardId"], x["slug"]) for x in body["links"]) == [("YYYYY", "b"), ("ZZZZZ", "a")]
    assert body["blocked"] == []
    # With a shelf of only book b, the link to a is reported as a bare ID: no slug, no title.
    shelf("kA", ["b"])
    body = child_links(client)
    assert body["links"] == [{"cardId": "YYYYY", "slug": "b", "start": "resume", "loop": False}]
    assert body["blocked"] == ["ZZZZZ"]
    assert "Book a" not in json.dumps(body) and '"a"' not in json.dumps(body)
    # A sibling with no shelf still gets both.
    assert len(child_links(client, KID2)["links"]) == 2


def test_a_story_lock_limits_a_childs_links(client):
    link(client, "ZZZZZ", "a")
    link(client, "YYYYY", "b")
    with get_db() as conn:
        conn.execute("UPDATE users SET story_lock = 1, story_lock_slug = 'b' WHERE id = 'kA'")
    body = child_links(client)
    assert body["links"] == [{"cardId": "YYYYY", "slug": "b", "start": "resume", "loop": False}]
    assert body["blocked"] == ["ZZZZZ"]


def test_a_link_to_a_book_the_family_lost_shows_for_removal(client):
    link(client, "ZZZZZ", "a")
    with get_db() as conn:
        sharing.unshare_cards(conn, ["hA"], ["a"])
    item = client.get("/api/nfc/links", headers=OA()).json()["links"][0]
    assert item["cardId"] == "ZZZZZ" and item["slug"] is None and item["title"] is None
    assert child_links(client)["blocked"] == ["ZZZZZ"]
    assert client.delete("/api/nfc/links/ZZZZZ", headers=OA()).json()["links"] == []


def test_the_switch_is_off_by_default_and_refuses_a_card_with_its_own_book(client):
    assert client.get("/api/nfc/links", headers=OA()).json()["allowRelink"] is False
    refused = link(client, "BBBBB", "a")
    assert refused.status_code == 409
    assert client.get("/api/nfc/links", headers=OA()).json()["links"] == []
    # A card whose own book is not in this family's library is linkable (family B has no book a).
    assert link(client, "AAAAA", "b", who=OB).status_code == 200
    # Switching it on lets a parent relink, and the choice sticks.
    assert relink(client, True, who=PA).json()["allowRelink"] is True
    assert link(client, "BBBBB", "a", who=PA).status_code == 200
    assert client.get("/api/nfc/links", headers=OA()).json()["allowRelink"] is True
    assert relink(client, False).json()["allowRelink"] is False
    assert link(client, "CCCCC", "a").status_code == 409


def test_a_lantern_tag_slug_counts_as_its_own_book(client):
    assert link(client, "a", "b").status_code == 409
    assert link(client, "zz.tag_1", "b").status_code == 200


def test_precedence_with_the_switch_off_for_a_child(client):
    relink(client, True)
    link(client, "BBBBB", "a")
    link(client, "ZZZZZ", "c")
    relink(client, False)
    # The family has book b, so the leftover link does not take over the card, whatever the child's shelf says.
    shelf("kA", ["c"])
    body = child_links(client)
    assert body["links"] == [{"cardId": "ZZZZZ", "slug": "c", "start": "resume", "loop": False}]
    assert body["blocked"] == []
    # An adult is told every link; the app lets the card's own book win while the switch is off.
    adult = client.get("/api/nfc/links", headers=OA()).json()
    assert adult["allowRelink"] is False and {x["cardId"] for x in adult["links"]} == {"BBBBB", "ZZZZZ"}


def test_precedence_with_the_switch_on_for_a_child(client):
    relink(client, True)
    link(client, "BBBBB", "a")
    link(client, "CCCCC", "c")
    shelf("kA", ["b", "c"])
    body = child_links(client)
    assert body["links"] == [{"cardId": "CCCCC", "slug": "c", "start": "resume", "loop": False}]
    # Linked to a book the child may not open: only the bare ID, so the app shows its normal "not on your shelf".
    assert body["blocked"] == ["BBBBB"]
    shelf("kA", ["a"])
    body = child_links(client)
    assert body["links"] == [{"cardId": "BBBBB", "slug": "a", "start": "resume", "loop": False}] and body["blocked"] == ["CCCCC"]


def test_bad_card_ids_are_refused(client):
    assert link(client, "x" * 65, "a").status_code == 400
    assert link(client, "a b", "a").status_code == 400
    assert link(client, "a%20b", "a").status_code == 400
    assert link(client, "\u00fcn\u00ef", "a").status_code == 400
    assert link(client, "x" * 64, "a").status_code == 200
    assert client.delete("/api/nfc/links/" + "x" * 65, headers=OA()).status_code == 404
    assert nfc_links.clean_card_id("AbCdE") == "AbCdE" and nfc_links.clean_card_id("abcde") == "abcde"
    assert nfc_links.clean_card_id(None) is None and nfc_links.clean_card_id("a/b") is None


def test_ids_are_case_sensitive(client):
    link(client, "zzzzz", "a")
    link(client, "ZZZZZ", "c")
    got = {x["cardId"]: x["slug"] for x in client.get("/api/nfc/links", headers=OA()).json()["links"]}
    assert got == {"zzzzz": "a", "ZZZZZ": "c"}


def test_bad_or_hidden_books_are_refused(client):
    assert link(client, "ZZZZZ", "nope").status_code == 404
    assert client.put("/api/nfc/links/ZZZZZ", json={}, headers=OA()).status_code == 422
    assert client.put("/api/nfc/links/ZZZZZ", json={"slug": ""}, headers=OA()).status_code == 404
    # Book d exists but is not shared with family A.
    assert link(client, "ZZZZZ", "d").status_code == 404
    assert link(client, "ZZZZZ", "d", who=OB).status_code == 200
    # Family B does not have book a.
    assert link(client, "ZZZZZ", "a", who=OB).status_code == 404


def test_the_number_of_links_is_capped(client, monkeypatch):
    monkeypatch.setattr(routes_nfc, "MAX_LINKS", 3)
    for n in range(3):
        assert link(client, f"Z{n}", "a").status_code == 200
    assert link(client, "Z9", "a").status_code == 409
    # Changing an existing link is not a new one.
    assert link(client, "Z1", "c").status_code == 200
    assert link(client, "Z9", "b", who=OB).status_code == 200
    assert nfc_links.MAX_LINKS == 200


def test_deleting_a_family_removes_its_links(client):
    link(client, "ZZZZZ", "a")
    link(client, "ZZZZZ", "b", who=OB)
    with get_db() as conn:
        conn.execute("DELETE FROM households WHERE id = 'hA'")
        left = [(r["household_id"], r["card_id"]) for r in conn.execute("SELECT household_id, card_id FROM nfc_card_links")]
    assert left == [("hB", "ZZZZZ")]


def test_a_removed_audiobookshelf_card_takes_its_links(client):
    with get_db() as conn:
        conn.execute("INSERT INTO abs_sources (id, name, base_url, api_key, created_at) VALUES ('src', 'Home', 'https://x.test', 'k', 0)")
        conn.execute(
            "INSERT INTO abs_cards (slug, card_id, source_id, item_id, title, tracks, chapters, created_at, updated_at) "
            "VALUES ('abs-x', 'abs-x', 'src', 'li', 'X', '[]', '[]', 0, 0)"
        )
        nfc_links.save_link(conn, "hA", "ZZZZZ", "abs-x", "oA")
        nfc_links.save_link(conn, "hA", "YYYYY", "a", "oA")
        assert abs_cards.delete_abs_card(conn, "abs-x")
        assert [r["card_id"] for r in conn.execute("SELECT card_id FROM nfc_card_links")] == ["YYYYY"]


def test_options_default_and_are_kept_when_left_out(client):
    body = link(client, "ZZZZZ", "a").json()
    assert (body["links"][0]["start"], body["links"][0]["loop"]) == ("resume", False)
    put = lambda payload, who=OA: client.put("/api/nfc/links/ZZZZZ", json=payload, headers=who())  # noqa: E731
    got = put({"slug": "a", "start": "beginning", "loop": True}).json()["links"][0]
    assert (got["start"], got["loop"]) == ("beginning", True)
    # An older app sends only the slug: another book, same options.
    got = put({"slug": "c"}, PA).json()["links"][0]
    assert (got["slug"], got["start"], got["loop"]) == ("c", "beginning", True)
    # One option at a time.
    got = put({"slug": "c", "loop": False}).json()["links"][0]
    assert (got["start"], got["loop"]) == ("beginning", False)
    got = put({"slug": "c", "start": "resume"}).json()["links"][0]
    assert (got["start"], got["loop"]) == ("resume", False)


def test_a_bad_start_is_refused_and_changes_nothing(client):
    link(client, "ZZZZZ", "a")
    for bad in ("end", "", "RESUME", 3):
        r = client.put("/api/nfc/links/ZZZZZ", json={"slug": "a", "start": bad}, headers=OA())
        assert r.status_code in (400, 422)
    assert client.put("/api/nfc/links/ZZZZZ", json={"slug": "a", "loop": "maybe"}, headers=OA()).status_code == 422
    assert client.get("/api/nfc/links", headers=OA()).json()["links"][0]["start"] == "resume"


def test_a_child_gets_the_options_on_the_links_they_may_open(client):
    client.put("/api/nfc/links/ZZZZZ", json={"slug": "a", "start": "beginning", "loop": True}, headers=OA())
    link(client, "YYYYY", "b")
    shelf("kA", ["a"])
    body = child_links(client)
    assert body["links"] == [{"cardId": "ZZZZZ", "slug": "a", "start": "beginning", "loop": True}]
    assert body["blocked"] == ["YYYYY"]


def test_options_on_a_card_with_its_own_book_follow_the_switch(client):
    refused = client.put("/api/nfc/links/BBBBB", json={"slug": "a", "loop": True}, headers=OA())
    assert refused.status_code == 409
    relink(client, True)
    assert client.put("/api/nfc/links/BBBBB", json={"slug": "a", "loop": True}, headers=OA()).status_code == 200
    relink(client, False)
    # Only the options change, but the card has its own book and relinking is off: still refused.
    assert client.put("/api/nfc/links/BBBBB", json={"slug": "a", "loop": False}, headers=OA()).status_code == 409
    relink(client, True)
    assert client.get("/api/nfc/links", headers=OA()).json()["links"][0]["loop"] is True


def test_the_migration_adds_the_options_to_a_live_table_and_keeps_its_rows(client):
    with get_db() as conn:
        conn.execute("DROP TABLE nfc_card_links")
        conn.execute(
            "CREATE TABLE nfc_card_links (household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE, "
            "card_id TEXT NOT NULL, slug TEXT NOT NULL, linked_by TEXT NOT NULL, linked_at REAL NOT NULL, "
            "PRIMARY KEY (household_id, card_id))"
        )
        conn.execute("INSERT INTO nfc_card_links VALUES ('hA', 'ZZZZZ', 'a', 'oA', 5)")
        for _ in range(2):
            nfc_links.init_nfc_links(conn)
        assert [c["name"] for c in conn.execute("PRAGMA table_info(nfc_card_links)")][-3:] == ["start_mode", "loop", "original_title"]
        assert nfc_links.list_links(conn, "hA") == [
            {"cardId": "ZZZZZ", "slug": "a", "linkedAt": 5, "start": "resume", "loop": False, "originalTitle": None}
        ]
    got = client.put("/api/nfc/links/ZZZZZ", json={"slug": "a", "loop": True}, headers=OA()).json()["links"]
    assert [(x["cardId"], x["start"], x["loop"]) for x in got] == [("ZZZZZ", "resume", True)]


def test_the_migration_is_idempotent_and_the_switch_starts_off(client):
    with get_db() as conn:
        nfc_links.init_nfc_links(conn)
        nfc_links.init_nfc_links(conn)
        assert {r["nfc_allow_relink"] for r in conn.execute("SELECT nfc_allow_relink FROM households")} == {0}


def put_title(client, card_id, title, who=OA):
    return client.put(f"/api/nfc/links/{card_id}/original-title", json={"title": title}, headers=who())


def adult_title(client, card_id, who=OA):
    return {x["cardId"]: x["originalTitle"] for x in client.get("/api/nfc/links", headers=who()).json()["links"]}[card_id]


def test_clean_original_title():
    clean = nfc_links.clean_original_title
    assert clean("Moana") == "Moana"
    assert clean("  Moa\tna\n\n 2  ") == "Moa na 2"
    # Control, format, line and paragraph separator characters become spaces.
    assert clean("A\x00B\u200bC\u2028D\u2029E\u202eF") == "A B C D E F"
    assert clean("x" * 300) == "x" * 120
    assert clean("   ") is None and clean("") is None and clean("\x00\u200b") is None
    assert clean(None) is None and clean(5) is None


def test_the_migration_adds_original_title_to_a_table_that_has_the_options(client):
    with get_db() as conn:
        conn.execute("DROP TABLE nfc_card_links")
        conn.execute(
            "CREATE TABLE nfc_card_links (household_id TEXT NOT NULL REFERENCES households(id) ON DELETE CASCADE, "
            "card_id TEXT NOT NULL, slug TEXT NOT NULL, linked_by TEXT NOT NULL, linked_at REAL NOT NULL, "
            "start_mode TEXT NOT NULL DEFAULT 'resume', loop INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (household_id, card_id))"
        )
        conn.execute("INSERT INTO nfc_card_links VALUES ('hA', 'ZZZZZ', 'a', 'oA', 5, 'beginning', 1)")
        for _ in range(2):
            nfc_links.init_nfc_links(conn)
        assert [c["name"] for c in conn.execute("PRAGMA table_info(nfc_card_links)")][-1] == "original_title"
        got = nfc_links.list_links(conn, "hA")[0]
        assert (got["start"], got["loop"], got["originalTitle"]) == ("beginning", True, None)


def test_the_original_title_is_kept_cleared_and_replaced_on_relinking(client):
    put = lambda payload, who=OA: client.put("/api/nfc/links/ZZZZZ", json={"slug": "a", **payload}, headers=who())  # noqa: E731
    assert put({}).json()["links"][0]["originalTitle"] is None
    assert put({"originalTitle": "  Moana\n"}).json()["links"][0]["originalTitle"] == "Moana"
    # Left out or null keeps it, even when the book changes.
    assert put({"slug": "c"}).json()["links"][0]["originalTitle"] == "Moana"
    assert put({"originalTitle": None}).json()["links"][0]["originalTitle"] == "Moana"
    assert put({"originalTitle": "Frozen"}, PA).json()["links"][0]["originalTitle"] == "Frozen"
    # An empty or blank one clears it.
    assert put({"originalTitle": ""}).json()["links"][0]["originalTitle"] is None
    put({"originalTitle": "Moana"})
    assert put({"originalTitle": " \n "}).json()["links"][0]["originalTitle"] is None
    # Over 500 raw characters is refused and changes nothing.
    put({"originalTitle": "Moana"})
    assert put({"originalTitle": "x" * 501}).status_code == 400
    assert adult_title(client, "ZZZZZ") == "Moana"
    # 500 is accepted and cut to 120 once cleaned.
    assert len(put({"originalTitle": "y" * 500}).json()["links"][0]["originalTitle"]) == 120


def test_the_original_title_endpoint_only_fills_an_empty_name(client):
    link(client, "ZZZZZ", "a")
    out = put_title(client, "ZZZZZ", "  Moana\x00 ")
    assert out.status_code == 200 and out.json()["links"][0]["originalTitle"] == "Moana"
    # A name already there (typed or looked up) is never replaced.
    assert put_title(client, "ZZZZZ", "Frozen", PA).json()["links"][0]["originalTitle"] == "Moana"
    # A blank name changes nothing and is still fine.
    link(client, "YYYYY", "b")
    assert put_title(client, "YYYYY", " \n ").status_code == 200
    assert adult_title(client, "YYYYY") is None
    put_title(client, "YYYYY", "x" * 900)
    assert adult_title(client, "YYYYY") == "x" * 120
    # Cleared on purpose, it can be filled again.
    client.put("/api/nfc/links/ZZZZZ", json={"slug": "a", "originalTitle": ""}, headers=OA())
    put_title(client, "ZZZZZ", "Frozen")
    assert adult_title(client, "ZZZZZ") == "Frozen"


def test_the_original_title_endpoint_needs_an_adult_and_a_link_of_the_family(client):
    link(client, "ZZZZZ", "a")
    assert put_title(client, "NOLNK", "Moana").status_code == 404
    assert put_title(client, "a b", "Moana").status_code == 404
    # Another family has no such link, and can not see or change this family's name.
    assert put_title(client, "ZZZZZ", "Moana", OB).status_code == 404
    assert adult_title(client, "ZZZZZ") is None
    link(client, "ZZZZZ", "b", who=OB)
    assert put_title(client, "ZZZZZ", "Cars", OB).json()["links"][0]["originalTitle"] == "Cars"
    assert adult_title(client, "ZZZZZ") is None
    # A child and a signed-out caller are refused.
    assert put_title(client, "ZZZZZ", "Moana", KID).status_code == 403
    assert client.put("/api/nfc/links/ZZZZZ/original-title", json={"title": "x"}).status_code == 401
    assert adult_title(client, "ZZZZZ") is None


def test_the_original_title_falls_back_to_the_cards_own_book(client):
    relink(client, True)
    link(client, "BBBBB", "a")
    # Card BBBBB's own book is "Book b", which the family has.
    assert adult_title(client, "BBBBB") == "Book b"
    # A stored name wins over the own book's title.
    client.put("/api/nfc/links/BBBBB", json={"slug": "a", "originalTitle": "My name"}, headers=OA())
    assert adult_title(client, "BBBBB") == "My name"
    # Family B does not have book a, so a card whose own book it lacks has no name to show.
    link(client, "AAAAA", "b", who=OB)
    assert adult_title(client, "AAAAA", OB) is None


def test_a_child_never_gets_the_original_title(client):
    client.put("/api/nfc/links/ZZZZZ", json={"slug": "a", "originalTitle": "Moana"}, headers=OA())
    link(client, "YYYYY", "b")
    shelf("kA", ["a"])
    body = child_links(client)
    assert body["links"] == [{"cardId": "ZZZZZ", "slug": "a", "start": "resume", "loop": False}]
    assert "Moana" not in json.dumps(body) and "originalTitle" not in json.dumps(body)
