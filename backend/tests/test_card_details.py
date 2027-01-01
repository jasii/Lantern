"""Editing card details (uploaded and Audiobookshelf cards), the category/language facets, and the `abs` card IDs.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_cards, archives, card_overrides, routes_card_details, routes_library
from backend.db import get_db
from backend.tests.test_abs_cards import A, ROOT, env, library, make  # noqa: F401  (env is a fixture)


def upload_cards(env, monkeypatch, tmp_path):
    """Two uploaded cards, indexed from fake archive files."""
    archive_dir = tmp_path / "archives"
    archive_dir.mkdir(exist_ok=True)
    for name in ("one.7z", "two.7z"):
        (archive_dir / name).write_bytes(b"7z")
    meta = {
        "one.7z": {"Title": "Uploaded One", "Author": "Zed", "Description": "orig", "Category": "Stories", "CardID": "AAAAA", "Languages": "en"},
        "two.7z": {"Title": "Uploaded Two", "Category": "stories ", "CardID": "BBBBB", "Languages": "English"},
    }

    def fake_index(path):
        return {
            "slug": path.stem,
            "archiveName": path.name,
            "card": dict(meta[path.name]),
            "tracks": [],
            "chapters": [],
            "coverUrl": None,
            "downloadUrl": "",
        }

    monkeypatch.setattr(archives, "index_single_archive", fake_index)
    with get_db() as conn:
        for slug in ("one", "two"):
            conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hA', ?, 0)", (slug,))


def app_client(env):
    app = FastAPI()
    app.include_router(routes_card_details.router)
    app.include_router(routes_library.router)
    with TestClient(app) as c:
        return c


def card(client, slug):
    return next(c for c in library(client, ROOT()) if c["slug"] == slug)


def test_edit_uploaded_card_lays_over_archive_and_clears(env, monkeypatch, tmp_path):
    upload_cards(env, monkeypatch, tmp_path)
    client = app_client(env)
    r = client.patch("/api/admin/cards/one", json={"title": "  New Title ", "category": "Adventure", "age": "6-8", "language": "French"}, headers=ROOT())
    assert r.status_code == 200, r.text
    meta = r.json()["card"]["card"]
    assert meta["Title"] == "New Title" and meta["Category"] == "Adventure" and meta["AgeRange"] == "6-8" and meta["Languages"] == "French"
    assert meta["Author"] == "Zed"  # not sent: archive value stays
    # Library, search and category filter see it.
    assert card(client, "one")["card"]["Title"] == "New Title"
    assert [c["slug"] for c in client.get("/api/library?q=new title", headers=ROOT()).json()["cards"]] == ["one"]
    assert [c["slug"] for c in client.get("/api/library?category=adventure", headers=ROOT()).json()["cards"]] == ["one"]
    assert [c["slug"] for c in client.get("/api/library?language=french", headers=ROOT()).json()["cards"]] == ["one"]
    assert client.get("/api/cards/one", headers=ROOT()).json()["card"]["card"]["Title"] == "New Title"
    # A rescan (the archive indexed again) keeps it: the edit is not in the archive.
    assert card(client, "one")["card"]["Title"] == "New Title"
    # "" goes back to the archive's value; a null field is left alone.
    r = client.patch("/api/admin/cards/one", json={"title": "", "category": None}, headers=ROOT())
    assert r.json()["card"]["card"]["Title"] == "Uploaded One" and r.json()["card"]["card"]["Category"] == "Adventure"
    client.patch("/api/admin/cards/one", json={"category": "", "age": "", "language": ""}, headers=ROOT())
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) FROM card_overrides").fetchone()[0] == 0  # nothing left to keep
    assert card(client, "one")["card"]["Category"] == "Stories"


def test_edit_abs_card_survives_refresh(env):
    slug = make(env)["slug"]
    client = app_client(env)
    r = client.patch(f"/api/admin/cards/{slug}", json={"title": "Mine", "language": "Spanish", "category": ""}, headers=ROOT())
    assert r.status_code == 200, r.text
    meta = r.json()["card"]["card"]
    assert meta["Title"] == "Mine" and meta["Languages"] == "Spanish" and "Category" not in meta
    from backend.tests.test_abs_cards import STATE

    STATE.update(title="Renamed Upstream")
    assert env.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    meta = card(env, slug)["card"]
    assert meta["Title"] == "Mine" and meta["Languages"] == "Spanish" and "Category" not in meta
    assert meta["Author"] == "Ann Author"  # untouched fields still follow Audiobookshelf
    # An ABS card's title can't be blanked.
    assert client.patch(f"/api/admin/cards/{slug}", json={"title": " "}, headers=ROOT()).status_code == 422


def test_edit_validation_and_permissions(env, monkeypatch, tmp_path):
    upload_cards(env, monkeypatch, tmp_path)
    client = app_client(env)
    assert client.patch("/api/admin/cards/one", json={"title": "x"}, headers=A()).status_code == 403
    assert client.patch("/api/admin/cards/one", json={"title": "x"}).status_code == 401
    assert client.patch("/api/admin/cards/nope", json={"title": "x"}, headers=ROOT()).status_code == 404
    for body in ({"title": "t" * 201}, {"author": "a" * 201}, {"category": "c" * 201}, {"age": "a" * 201}, {"language": "l" * 201}, {"description": "d" * 5001}):
        assert client.patch("/api/admin/cards/one", json=body, headers=ROOT()).status_code == 422, body
    ok = {"title": "t" * 200, "description": "d" * 5000}
    assert client.patch("/api/admin/cards/one", json=ok, headers=ROOT()).status_code == 200


def test_facets(env, monkeypatch, tmp_path):
    upload_cards(env, monkeypatch, tmp_path)
    make(env, category="adventure", language="  Spanish ")
    client = app_client(env)
    assert client.get("/api/admin/card-facets", headers=A()).status_code == 403
    assert client.get("/api/admin/card-facets", headers=ROOT()).json() == {
        "categories": ["adventure", "Stories"],  # "Stories" and "stories " are one
        "languages": ["en", "English", "Spanish"],
    }
    # After an edit the old value goes away and the new one is listed.
    client.patch("/api/admin/cards/one", json={"category": "Zoo"}, headers=ROOT())
    client.patch("/api/admin/cards/two", json={"category": "zoo", "language": "english"}, headers=ROOT())
    facets = client.get("/api/admin/card-facets", headers=ROOT()).json()
    assert facets["categories"] == ["adventure", "Zoo"]
    assert facets["languages"] == ["en", "english", "Spanish"]


def test_existing_abs_card_ids_are_migrated_once(env):
    first = make(env, item="li_a")
    second = make(env, item="li_b")
    with get_db() as conn:
        conn.execute("UPDATE abs_cards SET card_id = '2EecW' WHERE slug = ?", (first["slug"],))
        conn.execute("UPDATE abs_cards SET card_id = 'ABSxyZ12' WHERE slug = ?", (second["slug"],))  # already prefixed (case ignored)
        assert abs_cards.migrate_card_ids(conn) == 1
        ids = {r["slug"]: r["card_id"] for r in conn.execute("SELECT slug, card_id FROM abs_cards")}
        assert ids[second["slug"]] == "ABSxyZ12"
        new = ids[first["slug"]]
        assert new.startswith("abs") and len(new) == 8 and new != "2EecW"
        assert abs_cards.migrate_card_ids(conn) == 0  # second run changes nothing
        assert {r["card_id"] for r in conn.execute("SELECT card_id FROM abs_cards")} == {new, "ABSxyZ12"}
        # Startup runs it too, and keeps the slug.
        conn.execute("UPDATE abs_cards SET card_id = 'old99' WHERE slug = ?", (first["slug"],))
    from backend import db

    db.init_db()
    with get_db() as conn:
        assert conn.execute("SELECT card_id FROM abs_cards WHERE slug = ?", (first["slug"],)).fetchone()[0].startswith("abs")


def test_migration_avoids_ids_of_uploaded_cards(env, monkeypatch):
    stamp = env.cache / "some-archive" / ".stamp.json"
    stamp.parent.mkdir()
    stamp.write_text('{"card_data": {"card": {"CardID": "absAAAAA"}}}')
    slug = make(env)["slug"]
    seq = iter("AAAAA" "aaaaa" "BBBBB")
    monkeypatch.setattr(abs_cards.secrets, "choice", lambda alphabet: next(seq))
    with get_db() as conn:
        conn.execute("UPDATE abs_cards SET card_id = 'xyz12' WHERE slug = ?", (slug,))
        abs_cards.migrate_card_ids(conn)
        assert conn.execute("SELECT card_id FROM abs_cards WHERE slug = ?", (slug,)).fetchone()[0] == "absBBBBB"


def test_overrides_helper_ignores_missing_table():
    import sqlite3

    conn = sqlite3.connect(":memory:")
    conn.row_factory = sqlite3.Row
    cards = [{"slug": "x", "card": {"Title": "T"}}]
    assert card_overrides.apply_overrides(cards, conn) == cards


def test_detail_edits_change_the_offline_manifest_version(env, monkeypatch, tmp_path):
    from backend.offline import manifest_card

    upload_cards(env, monkeypatch, tmp_path)
    client = app_client(env)
    before = manifest_card(card(client, "one"))["version"]
    assert client.patch("/api/admin/cards/one", json={"author": "Someone Else"}, headers=ROOT()).status_code == 200
    after = manifest_card(card(client, "one"))
    assert after["version"] != before and after["author"] == "Someone Else"
    # A changed card ID (the abs migration) re-syncs too.
    slug = make(env)["slug"]
    old = manifest_card(card(client, slug))["version"]
    with get_db() as conn:
        conn.execute("UPDATE abs_cards SET card_id = 'old99' WHERE slug = ?", (slug,))
        abs_cards.migrate_card_ids(conn)
    assert manifest_card(card(client, slug))["version"] != old
