"""Loudness measuring: the gain of a book, the worker, and what the library and the offline manifest say.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_loudness.py
Measuring is tried with the real ffmpeg when it is installed (those tests skip otherwise).
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import asyncio
import json
import math
import shutil
import subprocess
import time

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend import abs_cards, abs_source_client, archives, auth, db, loudness, offline, parental, ratelimit, sharing
from backend import routes_library, routes_library_stats, routes_offline
from backend.db import get_db, hash_secret
from backend.loudness import FileLoudness, book_gain

HAS_FFMPEG = bool(shutil.which("ffmpeg"))
KEY = "sekret-key-ABCD1234"
URL = "https://abs.example.test"


def F(duration, lufs, peak=-6.0, state="measured"):
    return FileLoudness(duration, state, lufs, peak)


# --- the gain of a book (pure) ---------------------------------------------------------------------


def test_a_book_at_the_target_needs_no_gain():
    assert book_gain([F(100, -16.0, -6.0)]) == 0.0


def test_a_quiet_book_is_raised_and_a_loud_one_lowered():
    assert book_gain([F(100, -22.0, -12.0)]) == 6.0
    assert book_gain([F(100, -10.0, -3.0)]) == -6.0


def test_the_peak_limits_the_gain_so_it_cannot_distort():
    # +9 dB would be wanted; a peak of -4 dBTP leaves room for 3 dB to stay under -1.
    assert book_gain([F(100, -25.0, -4.0)]) == 3.0
    # Rounding never goes past the ceiling.
    gain = book_gain([F(100, -25.0, -4.07)])
    assert gain == 3.0 and -4.07 + gain <= -1.0
    # The loudest peak of any file counts.
    assert book_gain([F(100, -25.0, -20.0), F(100, -25.0, -2.0)]) == 1.0


def test_the_gain_stays_within_12_db():
    assert book_gain([F(100, -40.0, -30.0)]) == 12.0
    assert book_gain([F(100, -1.0, -30.0)]) == -12.0


def test_files_are_averaged_by_energy_and_length():
    # Two equal halves, -13 and -19: energy mean is 3 dB under the louder one (about -15.98), not -16 straight.
    both = book_gain([F(100, -13.0, -30.0), F(100, -19.0, -30.0)])
    assert both == pytest.approx(-0.0 + (-16.0 - 10 * math.log10((10 ** -1.3 + 10 ** -1.9) / 2)), abs=0.06)
    # A short loud file barely moves a long quiet one.
    assert book_gain([F(1000, -22.0, -30.0), F(10, -10.0, -30.0)]) == pytest.approx(5.5, abs=0.3)


def test_the_gain_is_rounded_to_a_tenth():
    gain = book_gain([F(100, -21.37, -30.0)])
    assert gain == round(gain, 1) == 5.4


def test_nothing_is_said_until_every_file_is_measured():
    assert book_gain([F(100, -20.0), FileLoudness(100, "pending")]) is None
    assert book_gain([]) is None


def test_given_up_files_are_left_out_when_most_of_the_book_is_measured():
    given_up = FileLoudness(40, "failed")
    assert book_gain([F(60, -22.0, -12.0), given_up]) == 6.0
    assert book_gain([F(40, -22.0, -12.0), FileLoudness(60, "failed")]) is None
    assert book_gain([F(50, -22.0, -12.0), FileLoudness(50, "failed")]) == 6.0


@pytest.mark.parametrize("bad", [None, float("nan"), float("inf"), float("-inf"), -70.0, -120.0])
def test_silence_and_junk_give_no_gain(bad):
    assert book_gain([FileLoudness(100, "measured", bad, -6.0)]) is None
    assert book_gain([FileLoudness(100, "silent")]) is None


def test_a_silent_file_does_not_pull_the_average_down():
    assert book_gain([F(100, -22.0, -12.0), FileLoudness(100, "silent")]) == 6.0


def test_a_missing_or_junk_peak_does_not_stop_the_gain():
    assert book_gain([FileLoudness(100, "measured", -22.0, None)]) == 6.0
    assert book_gain([FileLoudness(100, "measured", -22.0, float("nan"))]) == 6.0


def test_zero_gain_is_never_negative_zero():
    assert math.copysign(1, book_gain([F(100, -16.0, -30.0)])) == 1.0


# --- reading ffmpeg's summary ---------------------------------------------------------------------

SUMMARY = """[Parsed_ebur128_0 @ 0x1] Summary:

  Integrated loudness:
    I:         -21.8 LUFS
    Threshold: -31.8 LUFS

  Loudness range:
    LRA:        20.0 LU

  True peak:
    Peak:      -17.7 dBFS
"""


def test_the_summary_is_read():
    assert loudness.parse_summary(SUMMARY) == (-21.8, -17.7)


def test_a_silent_summary_has_no_loudness_and_no_peak():
    text = SUMMARY.replace("-21.8", "-70.0").replace("-17.7", "-inf")
    assert loudness.parse_summary(text) == (None, None)


def test_junk_output_is_refused():
    with pytest.raises(ValueError):
        loudness.parse_summary("nothing useful")
    assert loudness.parse_summary(SUMMARY.replace("-17.7 dBFS", "nan dBFS")) == (-21.8, None)


def test_the_retry_delay_grows_and_is_capped():
    assert [loudness.retry_delay(n) for n in (1, 2, 3)] == [300, 600, 1200]
    assert loudness.retry_delay(50) == loudness.RETRY_CAP_SECONDS


# --- measuring with the real ffmpeg --------------------------------------------------------------


def make_tone(path, seconds=2, volume="0dB", source="sine=frequency=440:duration={s}"):
    done = subprocess.run(
        ["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i", source.format(s=seconds), "-af", f"volume={volume}", "-c:a", "aac", str(path)],
        capture_output=True,
    )
    if done.returncode != 0:
        pytest.skip("this ffmpeg can't make an m4a")
    return path


@pytest.fixture(scope="module")
def tones(tmp_path_factory):
    if not HAS_FFMPEG:
        pytest.skip("ffmpeg is not installed")
    root = tmp_path_factory.mktemp("tones")
    return {
        "loud": make_tone(root / "loud.m4a"),
        "quiet": make_tone(root / "quiet.m4a", volume="-12dB"),
        "silent": make_tone(root / "silent.m4a", source="anullsrc=d={s}"),
    }


def test_a_quieter_file_measures_lower(tones):
    loud, loud_peak = loudness.measure_file(tones["loud"], 2)
    quiet, quiet_peak = loudness.measure_file(tones["quiet"], 2)
    assert loud == pytest.approx(-21.8, abs=1.0)
    assert quiet == pytest.approx(loud - 12, abs=0.5)
    assert quiet_peak == pytest.approx(loud_peak - 12, abs=0.5)


def test_a_silent_file_measures_as_silence(tones):
    assert loudness.measure_file(tones["silent"], 2) == (None, None)


def test_a_file_that_is_not_audio_fails_without_naming_it(tmp_path):
    if not HAS_FFMPEG:
        pytest.skip("ffmpeg is not installed")
    junk = tmp_path / "secret-name.m4a"
    junk.write_bytes(b"not audio at all")
    with pytest.raises(OSError) as err:
        loudness.measure_file(junk, 2)
    assert "secret-name" not in str(err.value)


def test_the_scan_runs_at_low_priority_on_one_thread(tmp_path):
    args = loudness.ffmpeg_args(tmp_path / "a.m4a")
    assert "-threads" in args and args[args.index("-threads") + 1] == "1"
    assert "-vn" in args and "0:a:0" in args
    if shutil.which("nice"):
        assert args[:3] == [shutil.which("nice"), "-n", "19"]


# --- the worker and the routes ---------------------------------------------------------------------

AUDIO = b"fake audio bytes " * 100


def abs_track(num, size=len(AUDIO)):
    return {"title": f"T{num}", "start": 0.0, "duration": 6.0, "ino": str(100 + num), "mimeType": "audio/mp4", "size": size}


def archive_card(slug, tracks=2):
    return {
        "slug": slug,
        "card": {"Title": f"Book {slug}", "Author": "Ann"},
        "archiveName": f"{slug}.7z",
        "archiveSize": 1234,
        "coverUrl": f"/cache/{slug}/cover.png",
        "tracks": [
            {"num": n, "title": f"Part {n}", "duration": 6.0, "audioMember": f"audio/{n}.m4a", "audioFileName": f"{n}.m4a", "bytes": 100 + n, "sha256": None}
            for n in range(1, tracks + 1)
        ],
    }


def remote_handler(seen, request):
    seen.append(request)
    if request.headers.get("authorization") != f"Bearer {KEY}":
        return httpx.Response(401)
    if request.url.path.endswith("/file/101"):
        return httpx.Response(200, stream=httpx.ByteStream(REMOTE["file"]), headers={"content-type": "audio/mp4", "content-length": str(len(REMOTE["file"]))})
    return httpx.Response(404)


REMOTE = {"file": AUDIO}


def add_user(conn, uid, name, role="parent", pin=None, server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, parent_pin_hash, is_active, created_at, is_server_admin) "
        "VALUES (?, ?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("pw"), role, hash_secret(pin) if pin else None, 1 if server_admin else 0),
    )


@pytest.fixture()
def env(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    cache = tmp_path / "cache"
    cache.mkdir()
    for mod in (archives, abs_cards, routes_library):
        monkeypatch.setattr(mod, "CACHE_DIR", cache)
    monkeypatch.setattr(archives, "AUDIO_TMP_DIR", tmp_path / "audio")
    (tmp_path / "audio").mkdir()
    arch = tmp_path / "archives"
    arch.mkdir()
    (arch / "one.7z").write_bytes(b"x")
    monkeypatch.setattr(archives, "ARCHIVES_DIR", arch)
    monkeypatch.setattr(loudness, "ARCHIVES_DIR", arch)
    ratelimit._attempts.clear()
    abs_cards._last_cards = []
    REMOTE["file"] = AUDIO
    db.init_db()
    seen = []
    monkeypatch.setattr(abs_source_client, "_transport", httpx.MockTransport(lambda r: remote_handler(seen, r)))
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        add_user(conn, "root", "root", "admin", "9999", server_admin=True)
        conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES ('hA', 'hA', 'root', 0)")
        add_user(conn, "oA", "ownerA", pin="1111")
        conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('hA', 'oA', 'owner', 0)")
        conn.execute("UPDATE households SET owner_id = 'oA' WHERE id = 'hA'")
        conn.execute("INSERT INTO abs_sources (id, name, base_url, api_key, created_at) VALUES ('src', 'Home', ?, ?, 0)", (URL, KEY))
        conn.execute(
            "INSERT INTO abs_cards (slug, card_id, source_id, item_id, title, tracks, chapters, created_at, updated_at) VALUES ('abs-solo', 'abs-solo', 'src', 'li_solo', 'abs-solo', ?, '[]', 0, 0)",
            (json.dumps([abs_track(1)]),),
        )
        db.set_setting(conn, "sharing_migrated", "1")
        db.set_setting(conn, "first_seen_backfilled", "1")
        sharing.share_cards(conn, ["hA"], ["one", "abs-solo"])
    cards = lambda: [archive_card("one")] + abs_cards.load_cards()  # noqa: E731
    for mod in (archives, routes_library, routes_offline, routes_library_stats, loudness):
        monkeypatch.setattr(mod, "build_library", cards, raising=False)
    monkeypatch.setattr(loudness.archives, "build_library", cards)
    app = FastAPI()
    app.add_exception_handler(parental.RestBlocked, parental.rest_blocked_handler)
    for r in (routes_library.router, routes_offline.router):
        app.include_router(r)
    with TestClient(app) as c:
        c.cards = cards
        c.seen = seen
        c.monkeypatch = monkeypatch
        c.tmp = tmp_path
        c.headers = {"Authorization": f"Bearer {auth.create_access_token('oA', 'x', 'parent', household_id='hA')}"}
        yield c


def copy_member(source):
    def extract(archive_path, member, dest):
        shutil.copyfile(source, dest)

    return extract


def run(coro):
    return asyncio.run(coro)


def rows():
    with get_db() as conn:
        return {(r["slug"], r["file_track"]): dict(r) for r in conn.execute("SELECT * FROM audio_loudness")}


def measure_all(env, limit=20):
    deferred = {}
    for _ in range(limit):
        if run(loudness.measure_next(deferred)) is not None:
            return deferred
    raise AssertionError("never finished")


def scan_leftovers():
    folder = loudness.scan_dir()
    return [p for p in folder.rglob("*")] if folder.exists() else []


def library_item(env, slug):
    cards = env.get("/api/library", headers=env.headers).json()["cards"]
    return next(c for c in cards if c["slug"] == slug)


def test_archive_books_are_measured_and_the_unpacked_file_is_deleted(env, tones):
    env.monkeypatch.setattr(archives, "_extract_member", copy_member(tones["loud"]))
    env.monkeypatch.setattr(loudness.archives, "_extract_member", copy_member(tones["loud"]))
    measure_all(env)
    saved = {k: r for k, r in rows().items() if k[0] == "one"}
    assert set(saved) == {("one", 1), ("one", 2)}
    assert all(r["lufs"] == pytest.approx(-21.8, abs=1.0) and r["measured_at"] for r in saved.values())
    # The remote book's fake bytes are not audio: a failure was noted, and nothing was kept either way.
    assert rows()[("abs-solo", 1)]["failures"] == 1
    assert not any(p.is_file() for p in scan_leftovers())
    # Nothing was written into the audio cache.
    assert list((env.tmp / "audio").rglob("*")) == []


def test_remote_books_are_fetched_measured_and_deleted(env, tones):
    REMOTE["file"] = tones["quiet"].read_bytes()
    with get_db() as conn:
        conn.execute("UPDATE abs_cards SET tracks = ?", (json.dumps([abs_track(1, len(REMOTE["file"]))]),))
    env.monkeypatch.setattr(archives, "_extract_member", copy_member(tones["loud"]))
    measure_all(env)
    assert rows()[("abs-solo", 1)]["lufs"] == pytest.approx(-33.8, abs=1.0)
    assert not any(p.is_file() for p in scan_leftovers())
    assert list((env.tmp / "audio").rglob("*")) == []


def test_a_remote_file_over_the_size_cap_is_given_up_on_at_once(env):
    env.monkeypatch.setattr(loudness, "CAST_REMOTE_MAX_BYTES", 10)
    env.monkeypatch.setattr(archives, "_extract_member", lambda a, m, d: d.write_bytes(b""))
    env.monkeypatch.setattr(loudness.archives, "_extract_member", lambda a, m, d: d.write_bytes(b""))
    measure_all(env)
    assert rows()[("abs-solo", 1)]["failures"] == loudness.MAX_TRIES
    assert rows()[("abs-solo", 1)]["measured_at"] is None
    assert not any(p.is_file() for p in scan_leftovers())


def test_a_failure_is_backed_off_and_stops_after_three_tries(env):
    calls = []

    def broken(archive_path, member, dest):
        calls.append(member)
        raise OSError("boom")

    env.monkeypatch.setattr(loudness.archives, "_extract_member", broken)
    # Only the archive book is waiting; the remote one is measured by hand.
    with get_db() as conn:
        conn.execute("DELETE FROM abs_cards")
    deferred = measure_all(env)
    first = rows()[("one", 1)]
    assert first["failures"] == 1 and first["measured_at"] is None
    assert first["next_try"] > time.time() + loudness.RETRY_SECONDS - 5
    assert not any(p.is_file() for p in scan_leftovers())
    # Not yet due: nothing more is tried.
    before = len(calls)
    assert run(loudness.measure_next({})) is not None
    assert len(calls) == before
    # Due again, three tries in all, then it is left alone.
    for _ in range(5):
        with get_db() as conn:
            conn.execute("UPDATE audio_loudness SET next_try = 0")
        measure_all(env)
    assert {r["failures"] for r in rows().values()} == {loudness.MAX_TRIES}
    done = len(calls)
    with get_db() as conn:
        conn.execute("UPDATE audio_loudness SET next_try = 0")
    measure_all(env)
    assert len(calls) == done


def test_a_changed_file_is_measured_again_even_after_giving_up(env, tones):
    env.monkeypatch.setattr(loudness.archives, "_extract_member", lambda a, m, d: (_ for _ in ()).throw(OSError("boom")))
    with get_db() as conn:
        conn.execute("DELETE FROM abs_cards")
    for _ in range(4):
        with get_db() as conn:
            conn.execute("UPDATE audio_loudness SET next_try = 0")
        measure_all(env)
    assert {r["failures"] for r in rows().values()} == {loudness.MAX_TRIES}
    env.monkeypatch.setattr(loudness.archives, "_extract_member", copy_member(tones["loud"]))
    changed = lambda: [{**archive_card("one"), "archiveSize": 9999}]  # noqa: E731
    env.monkeypatch.setattr(loudness.archives, "build_library", changed)
    measure_all(env)
    assert all(r["measured_at"] and r["failures"] == 0 for r in rows().values())


def test_nothing_is_measured_while_someone_is_listening(env):
    with get_db() as conn:
        conn.execute(
            "INSERT INTO active_streams (session_id, user_id, username, card_slug, card_title, track_num, track_title, started_at, last_heartbeat_at) "
            "VALUES ('s', 'oA', 'o', 'one', 'One', 1, 'T', ?, ?)",
            (time.time(), time.time()),
        )
    env.monkeypatch.setattr(loudness.archives, "_extract_member", lambda a, m, d: pytest.fail("measured while listening"))
    assert run(loudness.measure_next({})) == loudness.BUSY_SECONDS
    assert rows() == {}
    # A player that stopped reporting no longer counts.
    with get_db() as conn:
        conn.execute("UPDATE active_streams SET last_heartbeat_at = ?", (time.time() - 3600,))
    assert not loudness.listening_now(get_db().__enter__())


def test_a_full_disk_waits_without_counting_a_failure(env):
    env.monkeypatch.setattr(loudness.shutil, "disk_usage", lambda p: shutil._ntuple_diskusage(100, 100, 0))
    env.monkeypatch.setattr(loudness.archives, "_extract_member", lambda a, m, d: pytest.fail("unpacked with no room"))
    deferred = measure_all(env)
    assert rows() == {}
    assert deferred and all(t > time.time() for t in deferred.values())


def test_leftovers_are_removed_at_startup(env):
    leftover = loudness.scan_dir() / "m-old"
    leftover.mkdir(parents=True)
    (leftover / "audio.m4a").write_bytes(b"x")
    loudness.clean_leftovers()
    assert not loudness.scan_dir().exists()


def test_the_worker_is_off_when_switched_off(env):
    env.monkeypatch.setattr(loudness, "LOUDNESS_SCAN", False)
    run(asyncio.wait_for(loudness.run(), timeout=5))
    assert rows() == {}


def test_the_worker_stops_cleanly_and_cleans_up(env):
    env.monkeypatch.setattr(loudness, "LOUDNESS_SCAN", True)
    leftover = loudness.scan_dir() / "m-old"
    leftover.mkdir(parents=True)
    (leftover / "audio.m4a").write_bytes(b"x")
    env.monkeypatch.setattr(loudness, "listening_now", lambda conn: True)

    async def go():
        task = asyncio.create_task(loudness.run())
        await asyncio.sleep(0.3)
        loudness.stop()
        task.cancel()
        try:
            await task
        except asyncio.CancelledError:
            pass

    run(go())
    assert not loudness.scan_dir().exists()


def test_removed_cards_lose_their_rows(env):
    with get_db() as conn:
        conn.execute("INSERT INTO audio_loudness (slug, file_track, fingerprint, lufs, peak, measured_at) VALUES ('gone', 1, 'f', -20, -5, 1)")
    env.monkeypatch.setattr(loudness, "listening_now", lambda conn: False)
    env.monkeypatch.setattr(loudness.archives, "_extract_member", lambda a, m, d: (_ for _ in ()).throw(OSError("x")))
    measure_all(env)
    assert ("gone", 1) not in rows()


def test_deleting_an_abs_card_deletes_its_measurements(env):
    with get_db() as conn:
        conn.execute("INSERT INTO audio_loudness (slug, file_track, fingerprint, lufs, peak, measured_at) VALUES ('abs-solo', 1, 'f', -20, -5, 1)")
        abs_cards.delete_abs_card(conn, "abs-solo")
    assert ("abs-solo", 1) not in rows()


# --- what the library, the card and the manifest say ---------------------------------------------


def set_measured(slug, lufs, peak=-12.0, tracks=None):
    cards = {c["slug"]: c for c in loudness_cards()}
    with get_db() as conn:
        stored = loudness._abs_stored(conn)
        for job in loudness.jobs_for(cards[slug], stored.get(slug)):
            conn.execute(
                "INSERT OR REPLACE INTO audio_loudness (slug, file_track, fingerprint, lufs, peak, measured_at) VALUES (?, ?, ?, ?, ?, ?)",
                (slug, job.file_track, job.fingerprint, lufs, peak, time.time()),
            )


def loudness_cards():
    return [archive_card("one")] + abs_cards.load_cards()


def test_gain_is_null_until_a_book_is_measured_then_a_number(env):
    assert library_item(env, "one")["gainDb"] is None
    assert library_item(env, "abs-solo")["gainDb"] is None
    set_measured("one", -22.0)
    set_measured("abs-solo", -10.0, peak=-3.0)
    assert library_item(env, "one")["gainDb"] == 6.0
    assert library_item(env, "abs-solo")["gainDb"] == -6.0


def test_the_card_detail_has_the_gain_too(env):
    assert env.get("/api/cards/one", headers=env.headers).json()["card"]["gainDb"] is None
    set_measured("one", -22.0)
    assert env.get("/api/cards/one", headers=env.headers).json()["card"]["gainDb"] == 6.0


def test_a_changed_file_drops_its_gain_until_it_is_measured_again(env):
    set_measured("one", -22.0)
    assert library_item(env, "one")["gainDb"] == 6.0
    env.monkeypatch.setattr(routes_library, "build_library", lambda: [{**archive_card("one"), "archiveSize": 1}])
    assert library_item(env, "one")["gainDb"] is None


def test_a_half_measured_book_has_no_gain_yet(env):
    with get_db() as conn:
        conn.execute("INSERT INTO audio_loudness (slug, file_track, fingerprint, lufs, peak, measured_at) VALUES ('one', 1, ?, -22, -12, 1)",
                     (loudness.jobs_for(archive_card("one"), None)[0].fingerprint,))
    assert library_item(env, "one")["gainDb"] is None


def test_the_library_does_not_ask_the_database_once_per_card(env):
    many = [archive_card(f"c{i}") for i in range(40)]
    seen = []
    with get_db() as conn:
        conn.set_trace_callback(lambda sql: seen.append(sql))
        loudness.gains(conn, many)
        conn.set_trace_callback(None)
    assert len([s for s in seen if "audio_loudness" in s]) == 1


def test_the_gain_does_not_leak_into_the_library_the_other_features_use(env):
    set_measured("one", -22.0)
    library_item(env, "one")
    assert all("gainDb" not in c for c in env.cards())


def manifest(env):
    return {c["slug"]: c for c in env.get("/api/offline/manifest", headers=env.headers).json()["cards"]}


def test_the_manifest_has_the_gain_and_its_version_does_not_change(env):
    before = manifest(env)
    assert before["one"]["gainDb"] is None and before["abs-solo"]["gainDb"] is None
    set_measured("one", -22.0)
    set_measured("abs-solo", -10.0, peak=-3.0)
    after = manifest(env)
    assert after["one"]["gainDb"] == 6.0 and after["abs-solo"]["gainDb"] == -6.0
    for slug in ("one", "abs-solo"):
        # The version is what makes a phone download a book again: a measurement must not change it.
        assert after[slug]["version"] == before[slug]["version"]
        assert after[slug]["files"] == before[slug]["files"]
        assert after[slug]["tracks"] == before[slug]["tracks"]
    single = env.get("/api/offline/cards/one", headers=env.headers).json()
    assert single["gainDb"] == 6.0 and single["version"] == before["one"]["version"]


def test_the_manifest_version_ignores_any_gain_value():
    card = archive_card("x")
    assert offline.manifest_card(card)["version"] == offline.manifest_card(card, gain=4.5)["version"] == offline.manifest_card(card, gain=-12.0)["version"]
    assert offline.manifest_card(card)["gainDb"] is None
    assert offline.manifest_card(card, gain=4.5)["gainDb"] == 4.5


def test_the_admin_stats_count_measured_files(env):
    set_measured("one", -22.0)
    with get_db() as conn:
        assert loudness.counts(conn, loudness_cards()) == {"files": 3, "measured": 2, "failed": 0}
    out = routes_library_stats.library_stats(admin={})
    assert out["loudness"] == {"files": 3, "measured": 2, "failed": 0}
