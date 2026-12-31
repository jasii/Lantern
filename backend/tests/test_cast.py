"""Casting: the family's devices, each child's casting choice, cast sessions and the public track links.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_cast.py
Cutting chapters is tried with the real ffmpeg when it is installed (those tests skip otherwise).
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import hashlib
import json
import logging
import shutil
import subprocess
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_cards, abs_source_client, archives, auth, cast, cast_cut, db, parental, ratelimit, sharing
from backend import routes_abs, routes_auth, routes_cast, routes_children, routes_family, routes_library, routes_streams
from backend.db import get_db, hash_secret

AUDIO = bytes(range(256)) * 8  # 2048 bytes
HAS_FFMPEG = bool(shutil.which("ffmpeg"))
KEY = "sekret-key-ABCD1234"
URL = "https://abs.example.test"


def _card(slug, title, tracks=2, **extra):
    return {
        "slug": slug,
        "card": {"Title": title, "Author": "Ann"},
        "archiveName": "",
        "coverUrl": f"/cache/{slug}/cover.png",
        "tracks": [
            {"num": n, "title": f"Part {n}", "duration": 60, "audioMember": f"audio/{n}.mp3", "audioFileName": f"{n}.mp3"}
            for n in range(1, tracks + 1)
        ],
        **extra,
    }


CARDS = [
    _card("a", "Book a"),
    _card("b", "Book b"),
    _card("c", "Book c"),
    # One file with two chapters: cast gets one cut file per chapter.
    {
        **_card("ch", "Chaptered", tracks=1),
        "tracks": [{"num": 1, "title": "Whole", "duration": 6, "audioMember": "audio/1.m4a", "audioFileName": "1.m4a"}],
        "chapters": [{"title": "One", "start": 0, "end": 3}, {"title": "Two", "start": 3, "end": 6}],
    },
]
SLUGS = [c["slug"] for c in CARDS] + ["abs-solo", "abs-chap"]


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("pw"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


def tok(uid, hid):
    return auth.create_access_token(uid, "x", "parent", household_id=hid)


def bearer(uid, hid):
    return {"Authorization": f"Bearer {tok(uid, hid)}"}


@pytest.fixture(scope="module")
def tone(tmp_path_factory):
    """A 6 second m4a, made with ffmpeg."""
    if not HAS_FFMPEG:
        pytest.skip("ffmpeg is not installed")
    path = tmp_path_factory.mktemp("tone") / "tone.m4a"
    done = subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=6", "-c:a", "aac", str(path)],
        capture_output=True,
    )
    if done.returncode != 0:
        pytest.skip("this ffmpeg can't make an m4a")
    return path


def probe_seconds(path):
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "default=nw=1:nk=1", str(path)], capture_output=True, text=True
    )
    return float(out.stdout.strip())


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    cache = tmp_path / "cache"
    audio_tmp = tmp_path / "audio"
    cache.mkdir()
    audio_tmp.mkdir()
    for mod in (archives, abs_cards, routes_library):
        monkeypatch.setattr(mod, "CACHE_DIR", cache)
    monkeypatch.setattr(archives, "AUDIO_TMP_DIR", audio_tmp)
    monkeypatch.setattr(archives, "ARCHIVES_DIR", tmp_path / "archives")
    ratelimit._attempts.clear()
    abs_cards._last_cards = []
    db.init_db()
    seen = []
    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(lambda r: remote(seen, r)))
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        add_user(conn, "root", "root", "admin", "9999", server_admin=True)
        for hid in ("hA", "hB"):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, 'root', 0)", (hid, hid))
        add_user(conn, "oA", "ownerA", pin="1111")
        add_user(conn, "pA", "parentA", pin="2222")
        add_user(conn, "kA", "Bo", "kid")
        add_user(conn, "kA2", "Al", "kid")
        add_user(conn, "oB", "ownerB", pin="5555")
        add_user(conn, "kB", "kidB", "kid")
        for hid, uid, role in (
            ("hA", "oA", "owner"), ("hA", "pA", "parent"), ("hA", "kA", "kid"), ("hA", "kA2", "kid"),
            ("hB", "oB", "owner"), ("hB", "kB", "kid"),
        ):
            join(conn, hid, uid, role)
        conn.execute("UPDATE households SET owner_id = 'oA' WHERE id = 'hA'")
        conn.execute("UPDATE households SET owner_id = 'oB' WHERE id = 'hB'")
        conn.execute("INSERT INTO abs_sources (id, name, base_url, api_key, created_at) VALUES ('src', 'Home', ?, ?, 0)", (URL, KEY))
        for slug, item, tracks, chapters in (
            ("abs-solo", "li_solo", [_abs_track(1, "audio/mpeg", 1024)], []),
            ("abs-chap", "li_chap", [_abs_track(1, "audio/mp4", 0)], [{"title": "One", "start": 0, "end": 3}, {"title": "Two", "start": 3, "end": 6}]),
        ):
            conn.execute(
                "INSERT INTO abs_cards (slug, card_id, source_id, item_id, title, tracks, chapters, created_at, updated_at) VALUES (?, ?, 'src', ?, ?, ?, ?, 0, 0)",
                (slug, slug, item, slug, json.dumps(tracks), json.dumps(chapters)),
            )
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")
        sharing.share_cards(conn, ["hA"], SLUGS)
        # Household B only gets book b, so "another family's book" is easy to try.
        sharing.share_cards(conn, ["hB"], ["b"])
    lib = lambda: [dict(c) for c in CARDS] + abs_cards.load_cards()  # noqa: E731
    for mod in (archives, routes_children, routes_library, routes_streams, routes_abs):
        monkeypatch.setattr(mod, "build_library", lib)
    for slug in ("a", "b", "c", "ch"):
        (cache / slug).mkdir()
        (cache / slug / "cover.png").write_bytes(b"\x89PNG-" + slug.encode())
    audio = tmp_path / "a.mp3"
    audio.write_bytes(AUDIO)
    monkeypatch.setattr(routes_cast, "ensure_audio_extracted", lambda slug, num, prefetch=True: (CARDS[0], CARDS[0]["tracks"][0], audio))
    app = FastAPI()
    app.add_exception_handler(parental.RestBlocked, parental.rest_blocked_handler)
    for r in (routes_auth.router, routes_family.router, routes_children.router, routes_library.router, routes_cast.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.audio = audio
        c.cache = cache
        c.audio_tmp = audio_tmp
        c.seen = seen
        c.monkeypatch = monkeypatch
        yield c


def _abs_track(num, mime, size):
    return {"title": f"T{num}", "start": 0.0, "duration": 6.0, "ino": str(100 + num), "mimeType": mime, "size": size}


REMOTE = {"file": AUDIO}


def remote(seen, request):
    seen.append(request)
    if request.headers.get("authorization") != f"Bearer {KEY}":
        return httpx.Response(401)
    data = REMOTE["file"]
    if request.url.path.endswith("/file/101"):
        rng = request.headers.get("range")
        if rng:
            lo, hi = (int(x) for x in rng.removeprefix("bytes=").split("-"))
            return httpx.Response(
                206,
                stream=httpx.ByteStream(data[lo : hi + 1]),
                headers={"content-type": "audio/mpeg", "content-range": f"bytes {lo}-{hi}/{len(data)}", "content-length": str(hi - lo + 1)},
            )
        return httpx.Response(200, stream=httpx.ByteStream(data), headers={"content-type": "audio/mp4", "content-length": str(len(data))})
    return httpx.Response(404)


PA = lambda: bearer("pA", "hA")  # noqa: E731
OA = lambda: bearer("oA", "hA")  # noqa: E731
KID = lambda: bearer("kA", "hA")  # noqa: E731
OB = lambda: bearer("oB", "hB")  # noqa: E731
KB = lambda: bearer("kB", "hB")  # noqa: E731


def add_device(client, device_id="dev-1", name="Kitchen speaker", who=PA):
    r = client.post("/api/cast/devices", json={"deviceId": device_id, "name": name}, headers=who())
    assert r.status_code == 200, r.text
    return r.json()


def rules(client, body, kid="kA", who=PA):
    r = client.put(f"/api/household/children/{kid}/rules", json=body, headers=who())
    assert r.status_code == 200, r.text
    return r.json()


def session(client, slug="a", device="dev-1", who=PA, expect=200, name=None):
    body = {"slug": slug, "deviceId": device}
    if name:
        body["deviceName"] = name
    r = client.post("/api/cast/sessions", json=body, headers=who())
    assert r.status_code == expect, r.text
    return r.json()


def get(client, url, **kw):
    return client.get(url, **kw)


# --- migration and defaults ---------------------------------------------------------------------


def test_casting_is_off_by_default_and_the_migration_is_idempotent(client):
    with get_db() as conn:
        cast.init_cast(conn)
        cast.init_cast(conn)
        cols = {c["name"] for c in conn.execute("PRAGMA table_info(users)")}
        assert "cast_mode" in cols
        assert {r["cast_mode"] for r in conn.execute("SELECT cast_mode FROM users")} == {"off"}
    assert rules(client, {})["castMode"] == "off"
    assert rules(client, {})["castDevices"] == []


def test_existing_child_gets_off_on_upgrade(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "old.db")
    db.init_db()
    with get_db() as conn:
        add_user(conn, "k1", "Kid", "kid")
        conn.execute("ALTER TABLE users DROP COLUMN cast_mode")
        conn.execute("DROP TABLE cast_sessions")
        conn.execute("DROP TABLE cast_devices")
        conn.execute("DROP TABLE cast_child_devices")
    db.init_db()
    with get_db() as conn:
        assert conn.execute("SELECT cast_mode FROM users WHERE id = 'k1'").fetchone()["cast_mode"] == "off"


# --- the family's devices -----------------------------------------------------------------------


def test_adult_adds_renames_lists_and_removes_devices(client):
    out = add_device(client)
    assert out == {"adult": True, "castMode": "any", "devices": [{"deviceId": "dev-1", "name": "Kitchen speaker"}], "maxDevices": 50}
    add_device(client, "dev-1", "  Kitchen   Nest ")
    add_device(client, "dev-2", "Bedroom TV", who=OA)
    listed = client.get("/api/cast/devices", headers=OA()).json()
    assert listed["devices"] == [{"deviceId": "dev-2", "name": "Bedroom TV"}, {"deviceId": "dev-1", "name": "Kitchen Nest"}]
    gone = client.delete("/api/cast/devices/dev-1", headers=PA())
    assert gone.status_code == 200 and [d["deviceId"] for d in gone.json()["devices"]] == ["dev-2"]
    assert client.delete("/api/cast/devices/dev-1", headers=PA()).status_code == 404


def test_devices_are_validated_and_limited(client):
    bad = lambda body: client.post("/api/cast/devices", json=body, headers=PA()).status_code  # noqa: E731
    assert bad({"deviceId": "has space", "name": "x"}) == 400
    assert bad({"deviceId": "a/b", "name": "x"}) == 400
    assert bad({"deviceId": "", "name": "x"}) == 400
    assert bad({"deviceId": "x" * 129, "name": "x"}) == 400
    assert bad({"deviceId": "ok", "name": "   "}) == 400
    assert bad({"deviceId": "ok", "name": "\x00\x01"}) == 400
    assert bad({"deviceId": "ok"}) == 422
    long = add_device(client, "long", "n" * 500)
    assert len(long["devices"][0]["name"]) == 80
    for i in range(49):
        add_device(client, f"d{i}", f"Device {i}")
    assert bad({"deviceId": "one-too-many", "name": "x"}) == 409
    add_device(client, "d0", "Renamed")  # a rename is not a new device


def test_children_and_other_families_can_not_manage_devices(client):
    add_device(client)
    assert client.post("/api/cast/devices", json={"deviceId": "z", "name": "z"}, headers=KID()).status_code == 403
    assert client.delete("/api/cast/devices/dev-1", headers=KID()).status_code == 403
    # Another family's adult does not see or reach this family's device.
    assert client.get("/api/cast/devices", headers=OB()).json()["devices"] == []
    assert client.delete("/api/cast/devices/dev-1", headers=OB()).status_code == 404
    assert client.get("/api/cast/devices", headers=PA()).json()["devices"][0]["deviceId"] == "dev-1"
    assert client.get("/api/cast/devices").status_code == 401
    # The same device ID may exist in two families without touching each other.
    add_device(client, "dev-1", "Their speaker", who=OB)
    assert client.get("/api/cast/devices", headers=PA()).json()["devices"][0]["name"] == "Kitchen speaker"


def test_child_sees_only_their_own_choice(client):
    add_device(client, "dev-1", "Kitchen")
    add_device(client, "dev-2", "Bedroom")
    assert client.get("/api/cast/devices", headers=KID()).json() == {"adult": False, "castMode": "off", "devices": [], "maxDevices": 50}
    rules(client, {"castMode": "chosen", "castDevices": ["dev-2"]})
    assert client.get("/api/cast/devices", headers=KID()).json()["devices"] == [{"deviceId": "dev-2", "name": "Bedroom"}]
    rules(client, {"castMode": "any"})
    seen = client.get("/api/cast/devices", headers=KID()).json()
    assert seen["castMode"] == "any" and seen["devices"] == []  # "any" needs no list


def test_removing_a_device_removes_it_from_every_child(client):
    add_device(client, "dev-1", "Kitchen")
    rules(client, {"castMode": "chosen", "castDevices": ["dev-1"]}, kid="kA")
    rules(client, {"castMode": "chosen", "castDevices": ["dev-1"]}, kid="kA2")
    client.delete("/api/cast/devices/dev-1", headers=PA())
    for kid in ("kA", "kA2"):
        assert rules(client, {}, kid=kid)["castDevices"] == []
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM cast_child_devices").fetchone()["n"] == 0


# --- the child's choice through the existing rules route ----------------------------------------


def test_rules_save_and_validate_the_casting_choice(client):
    add_device(client, "dev-1", "Kitchen")
    add_device(client, "dev-b", "Theirs", who=OB)
    out = rules(client, {"castMode": "chosen", "castDevices": ["dev-1"]})
    assert out["castMode"] == "chosen" and out["castDevices"] == ["dev-1"]
    bad = lambda body: client.put("/api/household/children/kA/rules", json=body, headers=PA()).status_code  # noqa: E731
    assert bad({"castMode": "everywhere"}) == 400
    assert bad({"castDevices": ["nope"]}) == 400
    assert bad({"castDevices": ["dev-b"]}) == 400  # another family's device
    assert client.put("/api/household/children/kB/rules", json={"castMode": "any"}, headers=PA()).status_code == 404
    assert client.put("/api/household/children/kA/rules", json={"castMode": "any"}, headers=KID()).status_code == 403
    # Other rules leave the casting choice alone.
    assert rules(client, {"dailyLimitMinutes": 30})["castMode"] == "chosen"
    assert client.get("/api/household/children/kA/rules", headers=PA()).json()["castDevices"] == ["dev-1"]


def test_me_tells_the_app_the_casting_mode(client):
    assert client.get("/api/auth/me", headers=KID()).json()["user"]["childRules"]["castMode"] == "off"
    rules(client, {"castMode": "any"})
    assert client.get("/api/auth/me", headers=KID()).json()["user"]["childRules"]["castMode"] == "any"
    assert client.get("/api/auth/me", headers=PA()).json()["user"]["childRules"] is None


# --- starting a session -------------------------------------------------------------------------


def test_session_json_and_hash_at_rest(client):
    out = session(client, "a", "dev-1", name="Kitchen")
    assert set(out) == {"id", "token", "expiresAt", "title", "author", "tracks", "cover"}
    assert len(out["token"]) >= 43 and out["id"].startswith("cs-")
    assert abs(out["expiresAt"] - (time.time() + 12 * 3600)) < 30
    assert out["title"] == "Book a" and out["author"] == "Ann"
    assert out["tracks"] == [
        {"num": 1, "title": "Part 1", "duration": 60.0, "url": f"/public/cast/{out['token']}/1", "contentType": "audio/mpeg"},
        {"num": 2, "title": "Part 2", "duration": 60.0, "url": f"/public/cast/{out['token']}/2", "contentType": "audio/mpeg"},
    ]
    assert out["cover"] == {"url": f"/public/cast/{out['token']}/cover", "contentType": "image/png"}
    with get_db() as conn:
        row = conn.execute("SELECT * FROM cast_sessions").fetchone()
        dump = json.dumps([dict(r) for r in conn.execute("SELECT * FROM cast_sessions")])
    assert row["token_hash"] == hashlib.sha256(out["token"].encode()).hexdigest()
    assert out["token"] not in dump
    assert (row["user_id"], row["card_slug"], row["device_id"], row["device_name"]) == ("pA", "a", "dev-1", "Kitchen")
    assert row["sign_in_key"] and abs(row["expires_at"] - row["created_at"] - 12 * 3600) < 1


def test_session_validation(client):
    post = lambda body, who=PA: client.post("/api/cast/sessions", json=body, headers=who()).status_code  # noqa: E731
    assert post({"slug": "a", "deviceId": "bad id"}) == 400
    assert post({"slug": "nope", "deviceId": "d"}) == 404
    assert post({"slug": "a" * 500, "deviceId": "d"}) == 404
    assert post({"slug": "a"}) == 422
    assert post({"slug": "c", "deviceId": "d"}, who=OB) == 404  # not shared with that family
    assert client.post("/api/cast/sessions", json={"slug": "a", "deviceId": "d"}).status_code == 401


def test_a_child_follows_the_casting_mode(client):
    add_device(client, "dev-1", "Kitchen")
    add_device(client, "dev-2", "Bedroom")
    session(client, "a", "dev-1", who=KID, expect=403)  # off by default
    rules(client, {"castMode": "chosen", "castDevices": ["dev-1"]})
    session(client, "a", "dev-1", who=KID)
    session(client, "a", "dev-2", who=KID, expect=403)
    session(client, "a", "unknown-device", who=KID, expect=403)
    rules(client, {"castMode": "any"})
    session(client, "a", "unknown-device", who=KID)
    rules(client, {"castMode": "off"})
    session(client, "a", "dev-1", who=KID, expect=403)
    # Adults may cast to anything, listed or not.
    session(client, "a", "never-added", who=PA)


def test_another_familys_device_does_not_count(client):
    add_device(client, "dev-b", "Theirs", who=OB)
    rules(client, {"castMode": "chosen", "castDevices": []})
    session(client, "a", "dev-b", who=KID, expect=403)


def test_session_runs_the_listening_checks(client):
    rules(client, {"castMode": "any"})
    # Curated shelf and story lock.
    with get_db() as conn:
        parental.set_shelf(conn, "kA", ["a"])
    rules(client, {"curated": True})
    session(client, "a", "d", who=KID)
    assert client.post("/api/cast/sessions", json={"slug": "b", "deviceId": "d"}, headers=KID()).status_code == 403
    rules(client, {"curated": False, "storyLock": True, "storyLockSlug": "c"})
    session(client, "c", "d", who=KID)
    assert client.post("/api/cast/sessions", json={"slug": "a", "deviceId": "d"}, headers=KID()).status_code == 403
    rules(client, {"storyLock": False, "storyLockSlug": None})
    # Quiet hours: a bare 403 saying "rest".
    now = parental.dt.datetime.now().astimezone()
    start = (now - parental.dt.timedelta(hours=1)).strftime("%H:%M")
    end = (now + parental.dt.timedelta(hours=1)).strftime("%H:%M")
    rules(client, {"quietStart": start, "quietEnd": end})
    r = client.post("/api/cast/sessions", json={"slug": "a", "deviceId": "d"}, headers=KID())
    assert r.status_code == 403 and r.json()["detail"] == "rest"
    session(client, "a", "d", who=PA)  # adults have no rest time


def test_a_person_has_at_most_ten_live_sessions_and_expired_ones_are_purged(client):
    first = session(client, "a")
    with get_db() as conn:
        conn.execute("UPDATE cast_sessions SET expires_at = ? WHERE id = ?", (time.time() - 1, first["id"]))
    tokens = [session(client, "a")["token"] for _ in range(12)]
    with get_db() as conn:
        rows = conn.execute("SELECT * FROM cast_sessions").fetchall()
        assert len(rows) == 10
        assert conn.execute("SELECT COUNT(*) AS n FROM cast_sessions WHERE id = ?", (first["id"],)).fetchone()["n"] == 0
    assert get(client, f"/public/cast/{tokens[0]}/1").status_code == 404  # the oldest was dropped
    assert get(client, f"/public/cast/{tokens[-1]}/1").status_code == 200


def test_the_owner_ends_their_session(client):
    s = session(client, "a")
    assert client.delete(f"/api/cast/sessions/{s['id']}", headers=OA()).status_code == 404  # not theirs
    assert get(client, s["tracks"][0]["url"]).status_code == 200
    assert client.delete(f"/api/cast/sessions/{s['id']}", headers=PA()).json() == {"ok": True}
    assert get(client, s["tracks"][0]["url"]).status_code == 404
    assert client.delete(f"/api/cast/sessions/{s['id']}", headers=PA()).status_code == 404


# --- the public links ---------------------------------------------------------------------------


def test_track_and_cover_are_served_with_the_right_headers(client):
    s = session(client, "a")
    r = get(client, s["tracks"][0]["url"], headers={"Origin": "http://tv.local"})
    assert r.status_code == 200 and r.content == AUDIO
    h = r.headers
    assert h["content-type"] == "audio/mpeg"
    assert h["cache-control"] == "private, no-store"
    assert h["referrer-policy"] == "no-referrer"
    assert h["access-control-allow-origin"] == "*"
    assert "credentials" not in " ".join(h).lower()
    assert {"content-range", "content-length"} <= {x.strip().lower() for x in h["access-control-expose-headers"].split(",")}
    cover = get(client, s["cover"]["url"])
    assert cover.status_code == 200 and cover.content == b"\x89PNG-a"
    assert cover.headers["content-type"] == "image/png" and cover.headers["cache-control"] == "private, no-store"
    assert cover.headers["access-control-allow-origin"] == "*"
    assert "sandbox" in cover.headers["content-security-policy"]


def test_ranges_and_head(client):
    s = session(client, "a")
    url = s["tracks"][0]["url"]
    r = get(client, url, headers={"Range": "bytes=10-19"})
    assert r.status_code == 206 and r.content == AUDIO[10:20]
    assert r.headers["content-range"] == f"bytes 10-19/{len(AUDIO)}"
    assert get(client, url, headers={"Range": "bytes=-5"}).content == AUDIO[-5:]
    assert get(client, url, headers={"Range": "bytes=99999-"}).status_code == 416
    h = client.head(url)
    assert h.status_code == 200 and h.content == b"" and h.headers["content-length"] == str(len(AUDIO))
    assert h.headers["accept-ranges"] == "bytes" and h.headers["content-type"] == "audio/mpeg"
    assert h.headers["access-control-allow-origin"] == "*"
    hc = client.head(s["cover"]["url"])
    assert hc.status_code == 200 and hc.content == b""


def test_unknown_expired_and_ended_links_all_look_the_same(client):
    s = session(client, "a")
    url = s["tracks"][0]["url"]
    unknown = get(client, "/public/cast/" + "A" * 43 + "/1")
    short = get(client, "/public/cast/short/1")
    with get_db() as conn:
        conn.execute("UPDATE cast_sessions SET expires_at = ?", (time.time() - 1,))
    expired = get(client, url)
    with get_db() as conn:
        conn.execute("DELETE FROM cast_sessions")
    gone = get(client, url)
    for r in (unknown, short, expired, gone):
        assert r.status_code == 404 and r.json() == {"detail": "Not found"}
        assert r.headers["cache-control"] == "private, no-store" and r.headers["referrer-policy"] == "no-referrer"


def test_wrong_track_and_path_tricks(client):
    s = session(client, "a")
    t = s["token"]
    for bad in ("3", "0", "01", "+1", "1.0", "-1", "%201", "1%20", "99999", "١", "1e0", "cover.png", "%2e%2e", "..", "."):
        assert get(client, f"/public/cast/{t}/{bad}").status_code == 404, bad
    # (A client folds "/1/../2" into "/2" before sending, so that one is just track 2.)
    for tricky in (f"/public/cast/{t}/..%2f1", f"/public/cast/{t}/1%2f..%2f2", f"/public/cast/{t}%2f../1", f"/public/cast/{t}/1%00", f"/public/cast//1"):
        assert get(client, tricky).status_code in (404, 307, 308), tricky
        assert get(client, tricky).content != AUDIO, tricky
    assert get(client, f"/public/cast/{t}/1").status_code == 200


def test_a_link_is_for_its_own_book_only(client):
    a = session(client, "a")
    b = session(client, "b")
    assert get(client, a["cover"]["url"]).content == b"\x89PNG-a"
    assert get(client, b["cover"]["url"]).content == b"\x89PNG-b"
    # A book without a picture has no cover link and no cover answer.
    (client.cache / "c" / "cover.png").unlink()
    c = session(client, "c")
    assert c["cover"] is None
    assert get(client, f"/public/cast/{c['token']}/cover").status_code == 404
    # A cover address that points outside the book's own folder is never served.
    CARDS[1]["coverUrl"] = "/cache/a/cover.png"
    try:
        assert get(client, b["cover"]["url"]).status_code == 404
    finally:
        CARDS[1]["coverUrl"] = "/cache/b/cover.png"


def test_wrong_tokens_are_limited_but_working_links_never_are(client, monkeypatch):
    s = session(client, "a")
    monkeypatch.setattr(ratelimit, "CAST_GUESSES", 5)
    codes = [get(client, f"/public/cast/{'B' * 42}{i % 10}/1").status_code for i in range(8)]
    assert codes[:5] == [404] * 5 and codes[5:] == [429] * 3
    assert get(client, s["tracks"][0]["url"]).status_code == 200  # a real link is not caught by it
    assert get(client, "/public/cast/" + "C" * 43 + "/1").status_code == 429
    assert "retry-after" in get(client, "/public/cast/" + "C" * 43 + "/1").headers


# --- rules that change after the session was made -----------------------------------------------


def test_a_child_session_follows_rule_changes(client):
    add_device(client, "dev-1", "Kitchen")
    rules(client, {"castMode": "chosen", "castDevices": ["dev-1"]})
    s = session(client, "a", "dev-1", who=KID)
    url = s["tracks"][0]["url"]
    assert get(client, url).status_code == 200

    # Shelf: the book leaves the curated shelf.
    with get_db() as conn:
        parental.set_shelf(conn, "kA", ["a"])
    rules(client, {"curated": True})
    assert get(client, url).status_code == 200
    with get_db() as conn:
        parental.set_shelf(conn, "kA", ["b"])
    assert get(client, url).status_code == 404
    rules(client, {"curated": False})
    assert get(client, url).status_code == 200

    # Story lock to another book.
    rules(client, {"storyLock": True, "storyLockSlug": "b"})
    assert get(client, url).status_code == 404
    rules(client, {"storyLock": False, "storyLockSlug": None})
    assert get(client, url).status_code == 200

    # Quiet hours: a bare 403.
    now = parental.dt.datetime.now().astimezone()
    rules(client, {"quietStart": (now - parental.dt.timedelta(hours=1)).strftime("%H:%M"), "quietEnd": (now + parental.dt.timedelta(hours=1)).strftime("%H:%M")})
    rest = get(client, url)
    assert rest.status_code == 403 and rest.content == b"" and rest.headers["cache-control"] == "private, no-store"
    assert get(client, s["cover"]["url"]).status_code == 403
    rules(client, {"quietStart": None, "quietEnd": None})
    assert get(client, url).status_code == 200

    # Casting turned off, then the device unticked.
    rules(client, {"castMode": "off"})
    assert get(client, url).status_code == 404
    with get_db() as conn:
        assert conn.execute("SELECT COUNT(*) AS n FROM cast_sessions").fetchone()["n"] == 0


def test_unticking_or_removing_the_device_ends_the_session(client):
    add_device(client, "dev-1", "Kitchen")
    add_device(client, "dev-2", "Bedroom")
    rules(client, {"castMode": "chosen", "castDevices": ["dev-1", "dev-2"]})
    one, two = session(client, "a", "dev-1", who=KID), session(client, "a", "dev-2", who=KID)
    rules(client, {"castDevices": ["dev-2"]})
    assert get(client, one["tracks"][0]["url"]).status_code == 404
    assert get(client, two["tracks"][0]["url"]).status_code == 200
    adult = session(client, "a", "dev-2")
    client.delete("/api/cast/devices/dev-2", headers=PA())
    assert get(client, two["tracks"][0]["url"]).status_code == 404
    assert get(client, adult["tracks"][0]["url"]).status_code == 404


def test_a_removed_book_share_or_family_member_ends_the_link(client):
    s = session(client, "a", who=PA)
    with get_db() as conn:
        conn.execute("DELETE FROM household_card_shares WHERE household_id = 'hA' AND card_slug = 'a'")
    assert get(client, s["tracks"][0]["url"]).status_code == 404
    with get_db() as conn:
        sharing.share_cards(conn, ["hA"], ["a"])
    assert get(client, s["tracks"][0]["url"]).status_code == 200
    with get_db() as conn:
        conn.execute("DELETE FROM household_members WHERE user_id = 'pA'")
    assert get(client, s["tracks"][0]["url"]).status_code == 404


def test_sign_out_password_change_and_deactivation_end_the_link(client):
    token = tok("pA", "hA")
    s = client.post("/api/cast/sessions", json={"slug": "a", "deviceId": "d"}, headers={"Authorization": f"Bearer {token}"}).json()
    other = session(client, "a", who=PA)  # another sign-in of the same person
    assert get(client, s["tracks"][0]["url"]).status_code == 200
    auth.sign_out(token)
    assert get(client, s["tracks"][0]["url"]).status_code == 404
    assert get(client, other["tracks"][0]["url"]).status_code == 200  # only the sign-in that made it ended

    with get_db() as conn:
        conn.execute("UPDATE users SET token_version = token_version + 1 WHERE id = 'pA'")
    assert get(client, other["tracks"][0]["url"]).status_code == 404

    fresh = client.post("/api/cast/sessions", json={"slug": "a", "deviceId": "d"}, headers=bearer("pA", "hA")).json()
    assert get(client, fresh["tracks"][0]["url"]).status_code == 200
    with get_db() as conn:
        conn.execute("UPDATE users SET is_active = 0 WHERE id = 'pA'")
    assert get(client, fresh["tracks"][0]["url"]).status_code == 404
    with get_db() as conn:
        conn.execute("UPDATE users SET is_active = 1 WHERE id = 'pA'")
    assert get(client, fresh["tracks"][0]["url"]).status_code == 200


def test_ending_playback_sessions_for_a_person_ends_their_cast_links(client):
    s = session(client, "a")
    auth.end_playback_sessions(user_id="pA")
    assert get(client, s["tracks"][0]["url"]).status_code == 404


def test_removing_a_person_from_the_family_ends_their_links(client):
    s = session(client, "a")
    auth.end_household_sessions("pA", "hA")
    assert get(client, s["tracks"][0]["url"]).status_code == 404


def test_expiry_is_checked_on_every_request(client):
    s = session(client, "a")
    assert get(client, s["tracks"][0]["url"]).status_code == 200
    with get_db() as conn:
        conn.execute("UPDATE cast_sessions SET expires_at = ?", (time.time() - 5,))
    assert get(client, s["tracks"][0]["url"]).status_code == 404


# --- cross-origin answers only on the two public paths ------------------------------------------


def test_cross_origin_headers_are_only_on_the_public_cast_paths(client):
    s = session(client, "a")
    origin = {"Origin": "http://tv.local"}
    for path in ("/api/library", "/api/audio/a/1", "/api/cards/a", "/api/cast/devices", "/cache/a/cover.png", "/api/auth/me"):
        r = client.get(path, headers={**origin, **PA()})
        assert r.status_code in (200, 404), (path, r.status_code)
        assert not any(k.lower().startswith("access-control-") for k in r.headers), path
        # Not even for a refused call.
        r = client.get(path, headers=origin)
        assert not any(k.lower().startswith("access-control-") for k in r.headers), path
    pre = client.options(s["tracks"][0]["url"], headers={**origin, "Access-Control-Request-Method": "GET", "Access-Control-Request-Headers": "range"})
    assert pre.status_code == 204
    assert pre.headers["access-control-allow-origin"] == "*"
    assert "range" in pre.headers["access-control-allow-headers"].lower()
    assert "access-control-allow-credentials" not in pre.headers
    assert client.options(s["cover"]["url"], headers=origin).status_code == 204
    # No other route answers OPTIONS.
    assert client.options("/api/audio/a/1", headers=origin).status_code == 405
    opts = [r.path for r in routes_cast.router.routes if "OPTIONS" in getattr(r, "methods", ())]
    assert opts and all(p.startswith("/public/cast/") for p in opts)


def test_the_real_app_answers_cross_origin_from_the_public_paths_without_credentials():
    from backend import main

    # The app already allowed any origin without credentials on every route (other sites call with their own token);
    # casting adds nothing there, and never turns credentials on.
    cors = [m for m in main.app.user_middleware if m.cls.__name__ == "CORSMiddleware"]
    assert len(cors) == 1 and cors[0].kwargs["allow_credentials"] is False


# --- the access log -----------------------------------------------------------------------------


def test_the_access_log_masks_cast_tokens(client):
    from backend import main

    token = "T" * 43
    assert cast.mask_cast_tokens(f"GET /public/cast/{token}/3?x=1 HTTP/1.1") == "GET /public/cast/***/3?x=1 HTTP/1.1"
    assert cast.mask_cast_tokens(f"/public/cast/{token}/cover") == "/public/cast/***/cover"
    assert cast.mask_cast_tokens("/api/library") == "/api/library"
    record = logging.LogRecord("uvicorn.access", logging.INFO, "", 0, '%s - "%s %s HTTP/%s" %d', ("1.2.3.4:5", "GET", f"/public/cast/{token}/2", "1.1", 200), None)
    assert any(isinstance(f, main._HideTokens) for f in logging.getLogger("uvicorn.access").filters)
    main._HideTokens().filter(record)
    assert token not in record.getMessage() and "/public/cast/***/2" in record.getMessage()
    # The existing masks still work.
    record = logging.LogRecord("uvicorn.access", logging.INFO, "", 0, "%s", ("/api/audio/a/1?token=secret",), None)
    main._HideTokens().filter(record)
    assert "secret" not in record.getMessage()


def test_no_route_prints_the_token_back(client, capsys):
    s = session(client, "a")
    get(client, s["tracks"][0]["url"])
    get(client, "/public/cast/" + "Z" * 43 + "/1")
    captured = capsys.readouterr()
    assert s["token"] not in captured.out + captured.err


# --- chapter files -------------------------------------------------------------------------------


def test_the_cut_uses_stream_copy_only():
    args = cast_cut.ffmpeg_args(cast_cut.Path("/in/x.m4a"), cast_cut.Path("/out/_tmp_y.m4a"), 3.0, 6.0)
    assert args[args.index("-c") + 1] == "copy"
    assert args.count("-c") == 1 and "-c:a" not in args and "-acodec" not in args and "-b:a" not in args
    assert args[args.index("-ss") + 1] == "3.000" and args[args.index("-t") + 1] == "3.000"


def test_chapter_names_and_types():
    assert cast.cut_extension("1 - Book.m4b") == ".m4a" and cast.cut_extension("x.mp3") == ".mp3" and cast.cut_extension("") == ".m4a"
    assert cast.audio_content_type("x.m4b") == "audio/mp4" and cast.audio_content_type("x.opus") == "audio/ogg"
    assert cast.audio_content_type("x.bin", "audio/flac") == "audio/flac"
    assert cast.audio_content_type("x", "text/html") == "audio/mpeg"


def _chaptered(client, tone):
    client.monkeypatch.setattr(
        routes_cast, "ensure_audio_extracted", lambda slug, num, prefetch=True: (CARDS[3], CARDS[3]["tracks"][0], tone)
    )
    calls = []
    real = cast_cut._run_ffmpeg
    client.monkeypatch.setattr(cast_cut, "_run_ffmpeg", lambda args: (calls.append(args), real(args))[1])
    return calls


def test_a_one_file_book_is_cast_as_one_cut_file_per_chapter(client, tone):
    calls = _chaptered(client, tone)
    s = session(client, "ch")
    assert [(t["num"], t["title"], t["duration"], t["contentType"]) for t in s["tracks"]] == [(1, "One", 3.0, "audio/mp4"), (2, "Two", 3.0, "audio/mp4")]
    r1 = get(client, s["tracks"][0]["url"])
    r2 = get(client, s["tracks"][1]["url"], headers={"Range": "bytes=0-99"})
    assert r1.status_code == 200 and r1.headers["content-type"] == "audio/mp4"
    assert r2.status_code == 206 and len(r2.content) == 100
    cuts = sorted(client.audio_tmp.rglob("cast-*"))
    assert [p.name for p in cuts] == ["cast-1-0-3000.m4a", "cast-1-3000-6000.m4a"]
    assert all(2.5 < probe_seconds(p) < 3.6 for p in cuts)  # a chapter, not the whole 6 seconds
    assert len(r1.content) == cuts[0].stat().st_size
    assert not list(client.audio_tmp.rglob("_tmp_*"))
    # The cut is cached: asking again, with or without a range, makes no new cut.
    get(client, s["tracks"][0]["url"])
    assert len(calls) == 2
    # Cache files are evicted like the unpacked tracks (all but the newest file), and made again when asked for.
    newest = client.audio_tmp / "other" / "1.m4a"
    newest.parent.mkdir()
    newest.write_bytes(b"x" * 10)
    os.utime(newest, (time.time() + 5, time.time() + 5))
    client.monkeypatch.setattr(archives, "AUDIO_CACHE_MAX_BYTES", 1)
    archives.evict_audio_cache_if_needed()
    assert not list(client.audio_tmp.rglob("cast-*"))
    client.monkeypatch.setattr(archives, "AUDIO_CACHE_MAX_BYTES", 10**9)
    assert get(client, s["tracks"][0]["url"]).status_code == 200
    assert len(calls) == 3


def test_one_cut_per_file_at_a_time(client, tone):
    calls = _chaptered(client, tone)
    s = session(client, "ch")
    url = s["tracks"][0]["url"]
    with ThreadPoolExecutor(4) as pool:
        results = list(pool.map(lambda _: get(client, url).status_code, range(4)))
    assert results == [200] * 4 and len(calls) == 1


def test_a_failed_cut_is_an_error_never_the_whole_file(client, tone):
    _chaptered(client, tone)

    def fail(args):
        raise cast_cut.CutError("boom")

    client.monkeypatch.setattr(cast_cut, "_run_ffmpeg", fail)
    s = session(client, "ch")
    r = get(client, s["tracks"][0]["url"])
    assert r.status_code == 502 and r.content != tone.read_bytes() and r.json() == {"detail": "Could not prepare this track"}
    assert r.headers["access-control-allow-origin"] == "*"
    assert not list(client.audio_tmp.rglob("cast-*")) and not list(client.audio_tmp.rglob("_tmp_*"))


def test_an_ffmpeg_that_hangs_is_stopped_by_its_timeout(client):
    seen = {}

    def broken(args, **kw):
        seen.update(kw)
        raise subprocess.TimeoutExpired(args, kw["timeout"])

    client.monkeypatch.setattr(cast_cut.shutil, "which", lambda name: "/usr/bin/ffmpeg")
    client.monkeypatch.setattr(cast_cut.subprocess, "run", broken)
    with pytest.raises(cast_cut.CutError):
        cast_cut._run_ffmpeg(["ffmpeg"])
    assert seen["timeout"] == cast_cut.CUT_TIMEOUT_SECONDS and seen["stdin"] == subprocess.DEVNULL


def test_bad_chapter_marks_are_refused(client, tmp_path):
    with pytest.raises(cast_cut.CutError):
        cast_cut.chapter_file("x", 1, 5.0, 5.0, "a.m4a", lambda: tmp_path / "a")
    with pytest.raises(cast_cut.CutError):
        cast_cut.chapter_file("x", 1, 0.0, 5.0, "a.m4a", lambda: None)


# --- Audiobookshelf books ------------------------------------------------------------------------


def test_an_audiobookshelf_book_is_proxied_with_ranges(client):
    s = session(client, "abs-solo")
    assert s["tracks"][0]["contentType"] == "audio/mpeg" and s["tracks"][0]["title"] == "T1"
    r = get(client, s["tracks"][0]["url"], headers={"Range": "bytes=2-5"})
    assert r.status_code == 206 and r.content == AUDIO[2:6]
    assert r.headers["content-range"] == f"bytes 2-5/{len(AUDIO)}" and r.headers["content-type"] == "audio/mpeg"
    assert r.headers["cache-control"] == "private, no-store" and r.headers["access-control-allow-origin"] == "*"
    assert KEY not in json.dumps(dict(r.headers))
    h = client.head(s["tracks"][0]["url"])
    assert h.status_code == 200 and h.content == b""


def test_an_audiobookshelf_chapter_is_fetched_once_capped_and_cut(client, tone):
    REMOTE["file"] = tone.read_bytes()
    try:
        calls = []
        real = cast_cut._run_ffmpeg
        client.monkeypatch.setattr(cast_cut, "_run_ffmpeg", lambda args: (calls.append(args), real(args))[1])
        s = session(client, "abs-chap")
        assert [t["contentType"] for t in s["tracks"]] == ["audio/mp4", "audio/mp4"]
        r1 = get(client, s["tracks"][0]["url"])
        r2 = get(client, s["tracks"][1]["url"])
        assert r1.status_code == 200 and r2.status_code == 200
        fetches = [q for q in client.seen if q.url.path.endswith("/file/101")]
        assert len(fetches) == 1  # the book's file was fetched once for both chapters
        assert fetches[0].headers["authorization"] == f"Bearer {KEY}"
        assert sorted(p.name for p in client.audio_tmp.rglob("cast-*")) == ["cast-1-0-3000.m4a", "cast-1-3000-6000.m4a"]
        assert all(2.5 < probe_seconds(p) < 3.6 for p in client.audio_tmp.rglob("cast-*"))
    finally:
        REMOTE["file"] = AUDIO


def test_a_remote_file_over_the_cap_is_not_kept(client, tone):
    REMOTE["file"] = tone.read_bytes()
    try:
        client.monkeypatch.setattr(cast_cut, "CAST_REMOTE_MAX_BYTES", 1000)
        s = session(client, "abs-chap")
        r = get(client, s["tracks"][0]["url"])
        assert r.status_code == 502
        assert not list(client.audio_tmp.rglob("*.m4a")) and not list(client.audio_tmp.rglob("_tmp_*"))
    finally:
        REMOTE["file"] = AUDIO


def test_a_remote_file_is_stopped_while_streaming_when_it_grows_past_the_cap(client):
    # No content-length: the cap is enforced on what actually arrives.
    client.monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(lambda r: httpx.Response(200, stream=httpx.ByteStream(b"x" * 5000))))
    client.monkeypatch.setattr(cast_cut, "CAST_REMOTE_MAX_BYTES", 1000)
    assert cast_cut.remote_source("abs-chap", 1) is None
    assert not [p for p in client.audio_tmp.rglob("*") if p.is_file()]


def test_a_race_for_the_same_source_is_safe(client):
    barrier = threading.Barrier(2)

    def go():
        barrier.wait()
        return cast_cut.remote_source("abs-chap", 1)

    with ThreadPoolExecutor(2) as pool:
        paths = [f.result() for f in [pool.submit(go), pool.submit(go)]]
    assert all(p and p.is_file() and p.read_bytes() == AUDIO for p in paths)


def test_a_file_over_the_cache_limit_is_not_evicted_right_after_it_is_made(tmp_path, monkeypatch):
    from backend import archives

    monkeypatch.setattr(archives, "AUDIO_TMP_DIR", tmp_path)
    monkeypatch.setattr(archives, "AUDIO_CACHE_MAX_BYTES", 100)
    old, big = tmp_path / "a" / "1.m4a", tmp_path / "b" / "src-1.m4b"
    for f, size in ((old, 50), (big, 500)):
        f.parent.mkdir()
        f.write_bytes(b"x" * size)
    now = time.time()
    os.utime(old, (now - 60, now - 60))
    os.utime(big, (now, now))
    archives.evict_audio_cache_if_needed()
    assert not old.exists() and big.exists()


@pytest.mark.skipif(not shutil.which("ffmpeg"), reason="needs ffmpeg")
def test_a_playlist_named_as_audio_is_not_followed(tmp_path):
    """ffmpeg must not open the files a playlist lists, whatever the playlist is called."""
    from backend import loudness

    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=d=2", "-c:a", "aac", str(tmp_path / "secret.aac")], check=True)
    evil = tmp_path / "book.m3u8"
    evil.write_text("#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:2,\nsecret.aac\n#EXT-X-ENDLIST\n")
    with pytest.raises(cast_cut.CutError):
        cast_cut._run_ffmpeg(cast_cut.ffmpeg_args(evil, tmp_path / "out.m4a", 0.0, 1.0))
    assert subprocess.run(loudness.ffmpeg_args(evil), capture_output=True).returncode != 0
