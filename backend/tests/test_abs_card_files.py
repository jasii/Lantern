"""The manifest and raw files of Audiobookshelf cards (GET /api/cards/{slug}/files) and the audio checksum worker.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_abs_card_files.py
"""
import asyncio
import hashlib
import io
import json
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

from PIL import Image

from backend import abs_audio_hashes, abs_card_files, abs_cards, abs_export, archives
from backend.db import get_db
from backend.tests.test_abs_cards import A, AUDIO, B, KEY, ROOT, URL, env, library, make  # noqa: F401  (env is a fixture)
from backend.tests.test_card_art import client, up  # noqa: F401  (client is a fixture)

SHA = hashlib.sha256(AUDIO).hexdigest()


def files(client, slug, headers=None):
    r = client.get(f"/api/cards/{slug}/files", headers=headers or ROOT())
    assert r.status_code == 200, r.text
    return r.json()


def hash_all(retry=None):
    """Runs the worker until nothing is left to try now."""
    retry = {} if retry is None else retry
    tried = 0
    while asyncio.run(abs_audio_hashes.hash_next(retry)) is None:
        tried += 1
    return tried


def audio_entries(out):
    return {k: v for k, v in out["manifest"]["files"].items() if k.startswith("audio_files/")}


def test_the_files_have_the_format_an_export_writes(client):
    slug = make(client)["slug"]
    out = files(client, slug)
    raw = out["raw"]
    assert set(raw) == {"manifest", "playlist", "card", "tracks"}
    with get_db() as db:
        row = abs_cards.get_row(db, slug)
    assert raw["card"] == abs_export.card_txt(row)
    assert raw["card"].startswith(f"Title:: Book One\nAuthor:: Ann Author\nCardID:: {row['card_id']}\nCategory:: Fantasy\n")
    assert raw["card"].endswith("Version:: 1\n" + f"CreatedAt:: {abs_export.iso_time(row['created_at'])}\nUpdatedAt:: {abs_export.iso_time(row['updated_at'])}\n")
    assert raw["tracks"] == "TrackNumber:: 1\nTitle:: One\nDuration:: 1800.000000\n\nTrackNumber:: 2\nTitle:: Two\nDuration:: 1800.000000\n"
    assert json.loads(raw["playlist"]) == {"cardId": row["card_id"], "title": "Book One", "metadata": {"author": "Ann Author", "category": "Fantasy"}, "content": {"chapters": []}}
    assert raw["playlist"] == abs_export.playlist_json(row)
    assert raw["manifest"] == abs_export.manifest_json(row["card_id"], out["manifest"]["files"])
    assert out["manifest"]["version"] == 1 and out["manifest"]["cardId"] == row["card_id"]
    # Every checksum is over the exact bytes.
    listed = out["manifest"]["files"]
    for name, text in (("card.txt", raw["card"]), ("tracks.txt", raw["tracks"]), ("playlist.json", raw["playlist"])):
        assert listed[name] == {"sha256": hashlib.sha256(text.encode()).hexdigest(), "bytes": len(text.encode())}
    cover = (client.cache / slug / row["cover_path"]).read_bytes()
    assert listed["images/cover_image.jpg"] == {"sha256": hashlib.sha256(cover).hexdigest(), "bytes": len(cover)}
    assert list(listed) == sorted(listed) and "manifest.json" not in listed


def test_a_one_file_book_is_one_audio_entry_while_tracks_follow_the_chapters(client):
    out = files(client, make(client)["slug"])
    assert list(audio_entries(out)) == ["audio_files/01 - Book One.m4a"]
    assert out["raw"]["tracks"].count("TrackNumber::") == 2
    multi = files(client, make(client, item="li_multi")["slug"])
    assert len(audio_entries(multi)) == 3 and multi["raw"]["tracks"].count("TrackNumber::") == 3


def test_renamed_tracks_and_chosen_icons_are_in_the_files(client):
    slug = make(client)["slug"]
    r = client.put(f"/api/admin/cards/{slug}/tracks/titles", json={"titles": {"2": "Second Part"}}, headers=ROOT())
    assert r.status_code == 200, r.text
    icon = io.BytesIO()
    Image.new("RGBA", (16, 16), (255, 0, 0, 255)).save(icon, "PNG")
    r = client.put(f"/api/admin/cards/{slug}/tracks/2/icon", files=up(icon.getvalue()), headers=ROOT())
    assert r.status_code == 200, r.text
    out = files(client, slug)
    assert "TrackNumber:: 2\nTitle:: Second Part\n" in out["raw"]["tracks"]
    with get_db() as db:
        served = abs_cards.track_icon_bytes(db, slug, 2)
    assert out["manifest"]["files"]["images/2.png"] == {"sha256": hashlib.sha256(served).hexdigest(), "bytes": len(served)}
    # Built on request: an edit shows the next time.
    client.put(f"/api/admin/cards/{slug}/tracks/titles", json={"titles": {"2": "Another"}}, headers=ROOT())
    assert "Title:: Another\n" in files(client, slug)["raw"]["tracks"]
    client.patch(f"/api/admin/cards/{slug}", json={"title": "New Name"}, headers=ROOT())
    assert files(client, slug)["raw"]["card"].startswith("Title:: New Name\n")


def test_a_hash_is_null_until_it_is_worked_out(client):
    slug = make(client)["slug"]
    out = files(client, slug)
    entry = audio_entries(out)["audio_files/01 - Book One.m4a"]
    assert entry == {"sha256": None, "bytes": 1024} and out["hashing"] is True
    assert hash_all() == 1
    out = files(client, slug)
    assert audio_entries(out)["audio_files/01 - Book One.m4a"] == {"sha256": SHA, "bytes": 1024} and out["hashing"] is False
    with get_db() as db:
        assert tuple(db.execute("SELECT size, sha256, bytes FROM abs_audio_hashes").fetchone()) == (1024, SHA, 1024)


def test_a_changed_size_makes_the_hash_null_again(client):
    slug = make(client)["slug"]
    hash_all()
    with get_db() as db:
        tracks = json.loads(abs_cards.get_row(db, slug)["tracks"])
        tracks[0]["size"] = 2048
        db.execute("UPDATE abs_cards SET tracks = ? WHERE slug = ?", (json.dumps(tracks), slug))
    out = files(client, slug)
    assert list(audio_entries(out).values()) == [{"sha256": None, "bytes": 2048}] and out["hashing"] is True
    # Audiobookshelf still sends 1024 bytes: a short read stores nothing.
    retry = {}
    assert asyncio.run(abs_audio_hashes.hash_next(retry)) is None and len(retry) == 1
    assert files(client, slug)["hashing"] is True


def test_a_failure_is_retried_later_and_does_not_block_other_files(client, monkeypatch, capsys):
    slug = make(client, item="li_multi")["slug"]
    real = abs_audio_hashes._hash_file

    def flaky(source, item_id, ino, size):
        if ino == "201":
            raise OSError(f"cannot reach {URL} with {KEY}")
        return real(source, item_id, ino, size)

    monkeypatch.setattr(abs_audio_hashes, "_hash_file", flaky)
    retry = {}
    assert hash_all(retry) == 3  # the failed one, then the two others
    out = files(client, slug)
    hashes = [e["sha256"] for _n, e in sorted(audio_entries(out).items())]
    assert hashes == [None, SHA, SHA] and out["hashing"] is True
    log = capsys.readouterr().out
    assert KEY not in log and URL not in log and "OSError" in log
    # Not tried again right away; due later with a growing delay.
    waits = asyncio.run(abs_audio_hashes.hash_next(retry))
    assert waits is not None and 0 < waits <= abs_audio_hashes.RETRY_SECONDS
    key = next(iter(retry))
    retry[key] = (0.0, retry[key][1])
    monkeypatch.setattr(abs_audio_hashes, "_hash_file", real)
    assert asyncio.run(abs_audio_hashes.hash_next(retry)) is None and key not in retry
    assert files(client, slug)["hashing"] is False
    # A second failure doubles the wait.
    delay = abs_audio_hashes.RETRY_SECONDS
    monkeypatch.setattr(abs_audio_hashes, "_hash_file", lambda *a: (_ for _ in ()).throw(OSError("x")))
    with get_db() as db:
        db.execute("DELETE FROM abs_audio_hashes")
    retry = {("src", "li_multi", "201"): (0.0, delay)}
    hash_all(retry)
    assert retry[("src", "li_multi", "201")][1] == delay * 2


def test_a_card_made_or_refreshed_wakes_the_worker(client, monkeypatch):
    woken = []
    monkeypatch.setattr(abs_audio_hashes, "wake", lambda: woken.append(1))
    slug = make(client)["slug"]
    assert client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT()).status_code == 200
    assert len(woken) == 2


def test_who_can_ask(client):
    slug = make(client)["slug"]
    assert files(client, slug, A())["raw"]["card"]
    assert client.get(f"/api/cards/{slug}/files", headers=B()).status_code == 404  # not shared with that household
    assert client.get(f"/api/cards/{slug}/files").status_code == 401
    assert client.get("/api/cards/abs-nope/files", headers=ROOT()).status_code == 404


def test_no_server_address_key_or_ids_in_the_files(client):
    slug = make(client)["slug"]
    hash_all()
    text = json.dumps(files(client, slug))
    for secret in (KEY, URL, "abs.example", "li_1", "ino", "itemId", "sourceId", '"111"'):
        assert secret not in text


def test_the_library_list_does_not_carry_the_files(client):
    make(client)
    hash_all()
    card = library(client, A())[0]
    assert "manifest" not in card and "raw" not in card


def test_delete_removes_the_checksums(client):
    slug = make(client)["slug"]
    other = make(client, item="li_multi")["slug"]
    hash_all()
    with get_db() as db:
        assert db.execute("SELECT COUNT(*) FROM abs_audio_hashes").fetchone()[0] == 4
    assert client.delete(f"/api/admin/abs-cards/{slug}", headers=ROOT()).status_code in (200, 204)
    with get_db() as db:
        assert {r["item_id"] for r in db.execute("SELECT item_id FROM abs_audio_hashes")} == {"li_multi"}
    assert other


def test_refresh_drops_checksums_of_files_that_are_gone(client):
    slug = make(client, item="li_multi")["slug"]
    hash_all()
    with get_db() as db:
        db.execute("INSERT INTO abs_audio_hashes (source_id, item_id, ino, size, sha256, bytes) VALUES ('src', 'li_multi', 'old', 1, 'x', 1)")
    client.post(f"/api/admin/abs-cards/{slug}/refresh", headers=ROOT())
    with get_db() as db:
        assert {r["ino"] for r in db.execute("SELECT ino FROM abs_audio_hashes")} == {"201", "202", "203"}


def test_an_uploaded_card_returns_its_own_files(client, monkeypatch):
    archives.ARCHIVES_DIR.mkdir(exist_ok=True)
    (archives.ARCHIVES_DIR / "up.7z").write_bytes(b"7z")
    monkeypatch.setattr(
        archives, "index_single_archive",
        lambda p: {"slug": p.stem, "archiveName": p.name, "card": {"Title": "U"}, "tracks": [], "coverUrl": None, "downloadUrl": "",
                   "manifest": {"files": {"a.txt": {}}}, "raw": {"card": "Title:: U\n", "manifest": "{}"}},
    )
    with get_db() as conn:
        conn.execute("INSERT INTO household_card_shares (household_id, card_slug, shared_at) VALUES ('hA', 'up', 0)")
    out = files(client, "up", A())
    assert out == {"manifest": {"files": {"a.txt": {}}}, "raw": {"card": "Title:: U\n", "manifest": "{}"}, "hashing": False}


def test_files_with_an_unknown_size_are_not_hashed(client):
    slug = make(client)["slug"]
    with get_db() as db:
        tracks = json.loads(abs_cards.get_row(db, slug)["tracks"])
        tracks[0]["size"] = 0
        db.execute("UPDATE abs_cards SET tracks = ? WHERE slug = ?", (json.dumps(tracks), slug))
        assert abs_audio_hashes.pending(db) == []
    out = files(client, slug)
    assert list(audio_entries(out).values()) == [{"sha256": None, "bytes": None}] and out["hashing"] is False
    assert abs_card_files.build({"slug": "nope"}) is None
