"""The AI cover of a card being made, and copying a card into a new draft. The picture provider and Audiobookshelf are stand-ins;
real ffmpeg makes the audio.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_duplicate_and_ai_cover.py
"""
import io
import json
import re
import threading

import httpx
import pytest
from PIL import Image

from backend import abs_cards, abs_import, abs_source_client, archives, audio_prep, cards_create, duplicate, icon_store, image_gen
from backend import routes_abs_import, routes_art, routes_cards_create, routes_icons
from backend.db import get_db
from backend.tests import test_abs_cards
from backend.tests.test_abs_cards import A, B, ROOT, make, png
from backend.tests.test_cards_create import body, make_audio, mp3, needs_ffmpeg, upload, wait

pytestmark = needs_ffmpeg

DRAFTS = "/api/admin/cards/drafts"


@pytest.fixture()
def client(tmp_path, monkeypatch):
    fixture = test_abs_cards.env.__wrapped__(tmp_path, monkeypatch)
    c = next(fixture)
    for r in (routes_cards_create.router, routes_abs_import.router, routes_art.router, routes_icons.router):
        c.app.include_router(r)
    c.tmp = tmp_path
    abs_import._cancelled.clear()
    monkeypatch.setattr(image_gen, "CACHE_DIR", c.cache)
    yield c
    next(fixture, None)


@pytest.fixture()
def painter(monkeypatch):
    """A stand-in picture provider: every picture is plain green, and the prompts are kept."""
    prompts = []

    def picture(prompt, s=None):
        prompts.append(prompt)
        out = io.BytesIO()
        Image.new("RGB", (638, 1011), (0, 200, 0)).save(out, "JPEG")
        return out.getvalue()

    monkeypatch.setattr(image_gen, "load_image_settings", lambda: {"provider": "openai", "api_key": "k", "model": "", "style": "Soft"})
    monkeypatch.setattr(image_gen, "is_ready", lambda s=None: True)
    monkeypatch.setattr(image_gen, "generate_image", picture)
    return prompts


def made(client, headers=ROOT, **extra):
    """A card made in Lantern from two mp3 files, the first with a chosen icon. Returns its slug."""
    icon = icon_store.store_png(png((16, 16)))
    files = [mp3(client, "01 - Alpha.mp3", 2), mp3(client, "02 - Beta.mp3", 3, freq=300)]
    draft = upload(client, files, headers()).json()
    tracks = [{"id": draft["tracks"][0]["id"], "iconId": icon}, {"id": draft["tracks"][1]["id"]}]
    r = client.post(f"{DRAFTS}/{draft['draftId']}/make", json=body(tracks, **extra), headers=headers())
    assert r.status_code == 201, r.text
    job = wait(client, r.json()["jobId"])
    assert job["results"][0]["status"] == "created", job
    return job["results"][0]["slug"]


def copy_of(client, slug, headers=ROOT):
    r = client.post("/api/admin/cards/duplicate", json={"slug": slug}, headers=headers())
    assert r.status_code == 201, r.text
    job = wait(client, r.json()["jobId"])
    assert job["kind"] == "duplicate" and job["status"] == "done", job
    result = job["results"][0]
    assert result["status"] == "created", result
    return result


def make_copy(client, result, headers=ROOT, **extra):
    """Makes the card from a copy's draft the way the apps do, from its prefill."""
    pre = result["prefill"]
    draft = client.get(f"{DRAFTS}/{result['draftId']}", headers=headers()).json()
    whole = {i["trackId"]: i["iconId"] for i in pre["trackIcons"]}
    tracks = []
    for t in draft["tracks"]:
        want = {"id": t["id"], "title": t["title"], "iconId": whole.get(t["id"])}
        if t["id"] in pre["splitTracks"]:
            want["split"] = True
            want["pieces"] = [{k: p[k] for k in ("start", "end", "iconId")} for p in pre["pieceIcons"] if p["trackId"] == t["id"]]
        tracks.append(want)
    fields = {k: pre[k] for k in ("title", "author", "description", "language", "category", "age")}
    r = client.post(f"{DRAFTS}/{result['draftId']}/make", json={**fields, "tracks": tracks, "order": pre["order"], **extra}, headers=headers())
    assert r.status_code == 201, r.text
    job = wait(client, r.json()["jobId"])
    assert job["results"][0]["status"] == "created", job
    return job["results"][0]["slug"]


def real_audio(client, monkeypatch, files, gate=None):
    """Makes the Audiobookshelf stand-in serve real audio: ino -> bytes."""

    def handle(request: httpx.Request) -> httpx.Response:
        m = re.fullmatch(r"/api/items/li_\w+/file/(\d+)", request.url.path)
        if not m:
            return httpx.Response(404)
        if gate:
            gate.wait(20)
        data = files[m.group(1)]
        return httpx.Response(200, stream=httpx.ByteStream(data), headers={"content-length": str(len(data))})

    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(handle))


def stored(slug, **columns):
    with get_db() as db:
        db.execute(
            f"UPDATE abs_cards SET {', '.join(f'{k} = ?' for k in columns)} WHERE slug = ?",
            (*(v if isinstance(v, (str, int, float)) else json.dumps(v) for v in columns.values()), slug),
        )
    abs_cards._last_cards = []


# --- AI cover -------------------------------------------------------------------------------------


def test_ai_cover_for_a_draft(client, painter):
    draft = upload(client, [mp3(client)]).json()
    other = upload(client, [mp3(client, "b.mp3")]).json()
    assert draft["cover"]["ai"] is False and draft["cover"]["upload"] is False and draft["cover"]["embedded"] is False
    base = f"{DRAFTS}/{draft['draftId']}/cover"
    assert client.post(f"{base}/generate", json={"title": "X"}, headers=A()).status_code == 403
    assert client.post(f"{base}/ai", json={"previewId": "x"}, headers=A()).status_code == 403
    r = client.post(f"{base}/generate", json={"title": "  "}, headers=ROOT())
    assert r.status_code == 400 and r.json()["detail"] == "Give the card a title first"
    idea = {"title": "The Frog", "author": "Ann", "description": "A pond.", "category": "stories", "language": "English", "extra": "night"}
    r = client.post(f"{base}/generate", json=idea, headers=ROOT())
    assert r.status_code == 200, r.text
    preview = r.json()["previewId"]
    for line in ("children's audiobook", "Title: The Frog", "Author: Ann", "Description: A pond.", "Style: Soft", "Also: night"):
        assert line in painter[0]
    assert client.get(r.json()["url"], headers=ROOT()).status_code == 200
    r = client.post(f"{DRAFTS}/{other['draftId']}/cover/ai", json={"previewId": preview}, headers=ROOT())
    assert r.status_code == 404
    assert client.get(f"{base}?which=ai", headers=ROOT()).status_code == 404
    r = client.post(f"{base}/ai", json={"previewId": preview}, headers=ROOT())
    assert r.status_code == 200 and r.json()["cover"]["ai"] is True, r.text
    assert client.get(f"{base}?which=ai", headers=ROOT()).status_code == 200
    assert client.get(f"{base}?which=upload", headers=ROOT()).status_code == 404
    assert client.get(f"{base}?which=embedded", headers=ROOT()).status_code == 404

    r = client.post(f"{DRAFTS}/{draft['draftId']}/make", json=body([{"id": draft["tracks"][0]["id"]}], coverDraft="ai"), headers=ROOT())
    assert r.status_code == 201, r.text
    slug = wait(client, r.json()["jobId"])["results"][0]["slug"]
    picture = Image.open(io.BytesIO(duplicate._picture(archives.get_card_by_slug(slug)["coverUrl"]))).convert("RGB")
    red, green, blue = picture.getpixel((picture.width // 2, picture.height // 2))
    assert green > 150 and red < 60 and blue < 60


def test_ai_cover_needs_a_provider(client, monkeypatch):
    monkeypatch.setattr(image_gen, "is_ready", lambda s=None: False)
    draft = upload(client, [mp3(client)]).json()
    r = client.post(f"{DRAFTS}/{draft['draftId']}/cover/generate", json={"title": "X"}, headers=ROOT())
    assert r.status_code == 400 and "picture making" in r.json()["detail"]


# --- copying a card -------------------------------------------------------------------------------


def test_copy_of_an_archive_card_through_to_make(client, monkeypatch):
    slug = made(client)
    with get_db() as db:
        db.execute(
            "INSERT INTO card_overrides (slug, track_titles, description, updated_at) VALUES (?, ?, ?, 0)",
            (slug, json.dumps({"2": "Renamed"}), "d" * 3000),
        )
    archive = archives.ARCHIVES_DIR / archives.get_card_by_slug(slug)["archiveName"]
    before = archive.read_bytes()
    result = copy_of(client, slug)
    pre = result["prefill"]
    assert result["itemId"] == slug and result["title"] == "My Story (copy)" == pre["title"]
    assert pre["duplicate"] is True and pre["author"] == "A. Writer" and pre["category"] == "stories" and pre["age"] == "4-7"
    assert pre["description"] == "d" * 3000 and pre["order"] is None and pre["splitTracks"] == [] and pre["pieceIcons"] == []
    assert "autoIcons" not in pre
    draft = client.get(f"{DRAFTS}/{result['draftId']}", headers=ROOT()).json()
    assert [t["title"] for t in draft["tracks"]] == ["Alpha", "Renamed"]
    assert draft["cover"]["upload"] is True and draft["cover"]["from"] == "card"
    # Only the chosen icon is carried, not the number icon of the second track.
    assert [i["trackId"] for i in pre["trackIcons"]] == [draft["tracks"][0]["id"]]
    assert client.get(pre["trackIcons"][0]["iconUrl"], headers=ROOT()).status_code == 200

    encoded = []
    real = audio_prep.to_mp3
    monkeypatch.setattr(audio_prep, "to_mp3", lambda *a, **k: encoded.append(a) or real(*a, **k))
    new = make_copy(client, result)
    assert not encoded  # already small MP3s
    card = archives.get_card_by_slug(new)
    assert card["card"]["CardID"].startswith("lnt") and new != slug
    assert [t["title"] for t in card["tracks"]] == ["Alpha", "Renamed"]
    assert card["card"]["Title"] == "My Story (copy)"
    assert archive.read_bytes() == before


def test_copy_of_a_one_file_book_keeps_chapters_order_and_icons(client, monkeypatch):
    slug = make(client)["slug"]
    real_audio(client, monkeypatch, {"111": make_audio(client.tmp / "book.m4a", 12, "m4a")})
    chapters = [{"title": "Three", "start": 8, "end": 12}, {"title": "One", "start": 0, "end": 4}, {"title": "Two", "start": 4, "end": 8}]
    icon = icon_store.store_png(png((16, 16)))
    with get_db() as db:
        track = json.loads(abs_cards.get_row(db, slug)["tracks"])[0]
    stored(slug, tracks=[{**track, "duration": 12}], chapters=chapters, custom_order=1, track_icons={"1": icon}, age="5+")
    result = copy_of(client, slug)
    pre = result["prefill"]
    draft = client.get(f"{DRAFTS}/{result['draftId']}", headers=ROOT()).json()
    (only,) = draft["tracks"]
    assert only["splitMarks"] is True and [c["title"] for c in only["chapters"]] == ["One", "Two", "Three"]
    assert pre["splitTracks"] == [only["id"]] and pre["age"] == "5+" and pre["trackIcons"] == []
    assert [(p["start"], p["iconId"]) for p in pre["pieceIcons"]] == [(8.0, icon)]
    assert [p["start"] for p in pre["order"]] == [8.0, 0.0, 4.0]

    new = make_copy(client, result)
    card = archives.get_card_by_slug(new)
    assert [t["title"] for t in card["tracks"]] == ["Three", "One", "Two"]
    assert duplicate._picture(card["tracks"][0]["iconUrl"]) == icon_store.icon_path(icon).read_bytes()


def test_copy_of_an_audiobookshelf_card_with_several_files(client, monkeypatch):
    slug = make(client, item="li_multi")["slug"]
    real_audio(client, monkeypatch, {str(200 + i): make_audio(client.tmp / f"{i}.mp3", i + 1) for i in (1, 2, 3)})
    result = copy_of(client, slug)
    draft = client.get(f"{DRAFTS}/{result['draftId']}", headers=ROOT()).json()
    assert [round(t["duration"]) for t in draft["tracks"]] == [2, 3, 4]
    assert [t["title"] for t in draft["tracks"]] == ["Chapter 0", "Chapter 1", "Chapter 2"]
    assert result["prefill"]["trackIcons"] == [] and draft["cover"]["from"] == "card"


def test_copy_permissions_and_family_limits(client):
    slug = made(client)  # shared with hA, which takes new cards, and not with hB
    assert client.post("/api/admin/cards/duplicate", json={"slug": slug}, headers=B()).status_code == 404
    assert client.post("/api/admin/cards/duplicate", json={"slug": "nothing"}, headers=ROOT()).status_code == 404
    result = copy_of(client, slug, A)
    assert [j["id"] for j in client.get("/api/admin/abs-import/jobs", headers=A()).json()["jobs"] if j["kind"] == "duplicate"]
    job_id = client.get("/api/admin/abs-import/jobs", headers=A()).json()["jobs"][0]["id"]
    assert client.get(f"/api/admin/abs-import/jobs/{job_id}", headers=A()).status_code == 200
    assert client.get(f"/api/admin/abs-import/jobs/{job_id}", headers=B()).status_code == 404
    assert client.get(f"{DRAFTS}/{result['draftId']}", headers=A()).status_code == 200
    assert client.get(f"{DRAFTS}/{result['draftId']}", headers=B()).status_code == 404
    assert client.get(result["prefill"]["trackIcons"][0]["iconUrl"], headers=A()).status_code == 200
    copy_of(client, slug, A)
    copy_of(client, slug, A)
    r = client.post("/api/admin/cards/duplicate", json={"slug": slug}, headers=A())
    assert r.status_code == 409 and "3 unfinished cards" in r.json()["detail"]


def test_one_copy_at_a_time_and_cancel_cleans_up(client, monkeypatch):
    slug = make(client, item="li_multi")["slug"]
    gate = threading.Event()
    real_audio(client, monkeypatch, {str(200 + i): make_audio(client.tmp / f"{i}.mp3", 1) for i in (1, 2, 3)}, gate)
    job_id = client.post("/api/admin/cards/duplicate", json={"slug": slug}, headers=ROOT()).json()["jobId"]
    r = client.post("/api/admin/cards/duplicate", json={"slug": slug}, headers=ROOT())
    assert r.status_code == 409 and "being copied" in r.json()["detail"]
    assert client.get(DRAFTS, headers=ROOT()).json()["drafts"] == []  # not one to open yet
    assert client.post(f"/api/admin/abs-import/jobs/{job_id}/cancel", headers=ROOT()).json()["status"] == "cancelled"
    gate.set()
    for _ in range(100):
        if job_id not in abs_import._tasks:
            break
        threading.Event().wait(0.1)
    assert job_id not in abs_import._tasks
    assert not list(cards_create.drafts_dir().iterdir())


def test_a_failed_or_cut_off_copy_leaves_no_draft(client, monkeypatch):
    slug = make(client, item="li_multi")["slug"]
    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(lambda request: httpx.Response(404)))
    job_id = client.post("/api/admin/cards/duplicate", json={"slug": slug}, headers=ROOT()).json()["jobId"]
    line = wait(client, job_id)["results"][0]
    assert line["status"] == "error" and line["message"] == "The audio server did not give a file" and "draftId" not in line
    assert not list(cards_create.drafts_dir().iterdir())

    draft = cards_create.new_draft()
    with get_db() as db:
        db.execute(
            "UPDATE abs_import_jobs SET status = 'interrupted', items_json = ? WHERE id = ?",
            (json.dumps([{"itemId": slug, "draftId": draft["id"], "title": "x"}]), job_id),
        )
    duplicate.cleanup_unfinished()
    assert not list(cards_create.drafts_dir().iterdir())
