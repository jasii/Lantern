"""Renaming tracks (uploaded and Audiobookshelf cards), kept in card_overrides.track_titles.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_track_titles.py
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

from backend import archives, routes_abs
from backend.db import get_db
from backend.offline import manifest_card
from backend.tests.test_abs_cards import A, ROOT, STATE, env, make  # noqa: F401  (env is a fixture)
from backend.tests.test_card_details import app_client, card


def upload_card(env, monkeypatch, tmp_path):
    archive_dir = tmp_path / "archives"
    archive_dir.mkdir(exist_ok=True)
    (archive_dir / "one.7z").write_bytes(b"7z")

    def fake_index(path):
        return {
            "slug": path.stem,
            "archiveName": path.name,
            "card": {"Title": "Uploaded One", "CardID": "AAAAA"},
            "tracks": [
                {"num": n, "title": f"Song {n}", "duration": 10.0, "audioUrl": f"/api/audio/one/{n}", "bytes": 5}
                for n in (1, 2, 3)
            ],
            "chapters": [],
            "coverUrl": None,
            "downloadUrl": "",
        }

    monkeypatch.setattr(archives, "index_single_archive", fake_index)
    with get_db() as conn:
        conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hA', 'one', 0)")


def put(client, slug, titles, headers=None):
    return client.put(f"/api/admin/cards/{slug}/tracks/titles", json={"titles": titles}, headers=headers or ROOT())


def titles_of(c):
    return [t["title"] for t in c["tracks"]]


def test_archive_card_rename_shows_everywhere_and_changes_the_version(env, monkeypatch, tmp_path):
    upload_card(env, monkeypatch, tmp_path)
    client = app_client(env)
    before = manifest_card(card(client, "one"))["version"]
    r = put(client, "one", {"2": "  Lullaby "})
    assert r.status_code == 200, r.text
    assert titles_of(r.json()["card"]) == ["Song 1", "Lullaby", "Song 3"]
    shown = card(client, "one")
    assert titles_of(shown) == ["Song 1", "Lullaby", "Song 3"] and shown["tracks"][1]["originalTitle"] == "Song 2"
    assert "originalTitle" not in shown["tracks"][0]
    detail = client.get("/api/cards/one", headers=ROOT()).json()["card"]
    assert titles_of(detail) == ["Song 1", "Lullaby", "Song 3"]
    manifest = manifest_card(shown)
    assert manifest["tracks"][1]["title"] == "Lullaby" and manifest["version"] != before
    assert client.get("/api/library?q=lullaby", headers=ROOT()).json()["cards"][0]["slug"] == "one"
    # An edit of the card's details keeps the titles, and so does resetting art.
    assert client.patch("/api/admin/cards/one", json={"author": "Z"}, headers=ROOT()).status_code == 200
    assert client.patch("/api/admin/cards/one", json={"author": ""}, headers=ROOT()).status_code == 200
    assert titles_of(card(client, "one"))[1] == "Lullaby"
    assert client.delete("/api/admin/cards/one/art", headers=ROOT()).status_code == 200
    assert titles_of(card(client, "one"))[1] == "Lullaby"


def test_reset_merge_and_row_cleanup(env, monkeypatch, tmp_path):
    upload_card(env, monkeypatch, tmp_path)
    client = app_client(env)
    put(client, "one", {"1": "A"})
    put(client, "one", {"3": "C"})
    assert titles_of(card(client, "one")) == ["A", "Song 2", "C"]
    put(client, "one", {"1": ""})
    assert titles_of(card(client, "one")) == ["Song 1", "Song 2", "C"]
    put(client, "one", {"3": ""})
    assert titles_of(card(client, "one")) == ["Song 1", "Song 2", "Song 3"]
    with get_db() as db:
        assert db.execute("SELECT COUNT(*) FROM card_overrides").fetchone()[0] == 0


def test_validation_and_permissions(env, monkeypatch, tmp_path):
    upload_card(env, monkeypatch, tmp_path)
    client = app_client(env)
    assert put(client, "one", {"4": "x"}).status_code == 422
    assert put(client, "one", {"0": "x"}).status_code == 422
    assert put(client, "one", {"two": "x"}).status_code == 422
    assert put(client, "one", {}).status_code == 422
    assert put(client, "one", {"1": "x" * 201}).status_code == 422
    assert put(client, "nope", {"1": "x"}).status_code == 404
    assert put(client, "one", {"1": "x"}, headers=A()).status_code == 403
    assert titles_of(card(client, "one"))[0] == "Song 1"


def test_abs_chapter_split_card_renames_by_displayed_number_and_survives_refresh(env):
    slug = make(env)["slug"]  # one file, two chapters: "One", "Two"
    client = app_client(env)
    assert put(client, slug, {"3": "x"}).status_code == 422
    assert put(client, slug, {"2": "The End"}).status_code == 200
    chapters = {"X-Lantern-Features": "chapters", **ROOT()}
    split = client.get(f"/api/cards/{slug}", headers=chapters).json()["card"]
    assert titles_of(split) == ["One", "The End"] and split["tracks"][1]["originalTitle"] == "Two"
    raw = client.get(f"/api/cards/{slug}", headers=ROOT()).json()["card"]
    assert titles_of(raw) == ["Book One"] or len(raw["tracks"]) == 1  # one file track stays as it was
    assert [c["title"] for c in routes_abs._card_to_abs_item(card(client, slug))["media"]["chapters"]] == ["One", "The End"]
    shown = manifest_card(card(client, slug), True)
    assert [t["title"] for t in shown["tracks"]] == ["One", "The End"]
    STATE.update(title="Renamed Upstream")
    assert env.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    again = client.get(f"/api/cards/{slug}", headers=chapters).json()["card"]
    assert titles_of(again) == ["One", "The End"]
    assert put(client, slug, {"2": ""}).status_code == 200
    assert titles_of(client.get(f"/api/cards/{slug}", headers=chapters).json()["card"]) == ["One", "Two"]


def test_abs_card_with_one_track_per_file(env):
    slug = make(env, item="li_multi")["slug"]
    client = app_client(env)
    assert put(client, slug, {"3": "Last"}).status_code == 200
    got = client.get(f"/api/cards/{slug}", headers=ROOT()).json()["card"]
    assert titles_of(got)[2] == "Last" and got["tracks"][2]["originalTitle"]
    item = routes_abs._card_to_abs_item(card(client, slug))
    assert item["media"]["tracks"][2]["title"] == "Last"
    # Deleting the card removes its saved titles.
    assert env.delete(f"/api/admin/abs-cards/{slug}", headers=ROOT()).status_code in (200, 204)
    with get_db() as db:
        assert db.execute("SELECT COUNT(*) FROM card_overrides WHERE slug = ?", (slug,)).fetchone()[0] == 0
