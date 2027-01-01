"""Run with: uv run --with pytest --with-requirements backend/requirements.txt pytest backend/tests"""
import datetime as dt

from backend.parental import (
    card_visible,
    evaluate_rest,
    in_quiet_window,
    parse_hhmm,
    quiet_window_end,
    remaining_seconds,
)


def at(h, m=0, day=10):
    return dt.datetime(2026, 12, day, h, m).astimezone()


def test_parse_hhmm():
    assert parse_hhmm("19:30") == 19 * 60 + 30
    assert parse_hhmm("7:05") == 7 * 60 + 5
    assert parse_hhmm("24:00") is None
    assert parse_hhmm("") is None
    assert parse_hhmm(None) is None


def test_same_day_window():
    s, e = parse_hhmm("13:00"), parse_hhmm("14:30")
    assert in_quiet_window(13 * 60, s, e)
    assert in_quiet_window(14 * 60 + 29, s, e)
    assert not in_quiet_window(14 * 60 + 30, s, e)
    assert not in_quiet_window(12 * 60, s, e)


def test_window_crossing_midnight():
    s, e = parse_hhmm("19:30"), parse_hhmm("07:00")
    assert in_quiet_window(19 * 60 + 30, s, e)
    assert in_quiet_window(23 * 60 + 59, s, e)
    assert in_quiet_window(0, s, e)
    assert in_quiet_window(6 * 60 + 59, s, e)
    assert not in_quiet_window(7 * 60, s, e)
    assert not in_quiet_window(12 * 60, s, e)
    assert not in_quiet_window(19 * 60 + 29, s, e)


def test_empty_or_equal_window_is_off():
    assert not in_quiet_window(100, None, None)
    assert not in_quiet_window(100, 60, 60)


def test_window_end_is_next_occurrence():
    end = parse_hhmm("07:00")
    assert quiet_window_end(at(22), end) == at(7, day=11)
    assert quiet_window_end(at(3), end) == at(7)


def test_remaining_seconds():
    assert remaining_seconds(None, 100) is None
    assert remaining_seconds(0, 100) is None
    assert remaining_seconds(30, 600) == 1200
    assert remaining_seconds(30, 5000) == 0


def test_evaluate_rest():
    assert evaluate_rest(at(12), None, None, None, 0) is None
    quiet = evaluate_rest(at(22), "19:30", "07:00", 60, 0)
    assert quiet and quiet["reason"] == "quiet_hours" and quiet["until"] == at(7, day=11).isoformat()
    limit = evaluate_rest(at(12), "19:30", "07:00", 30, 30 * 60)
    assert limit and limit["reason"] == "daily_limit" and limit["until"] == at(0, day=11).isoformat()
    assert evaluate_rest(at(12), "19:30", "07:00", 30, 29 * 60) is None


def test_card_visible():
    assert card_visible(100, False, 200)  # already there when approval turned on
    assert not card_visible(300, False, 200)  # newer, not approved
    assert card_visible(300, True, 200)
    assert not card_visible(100, False, None)


def test_quiet_end_is_dst_aware(monkeypatch):
    import os
    import time

    monkeypatch.setenv("TZ", "America/Los_Angeles")
    time.tzset()
    try:
        # Clocks go forward on 2026-03-08, so 22:00 on the 7th to 07:00 on the 8th is 8 hours, not 9.
        now = dt.datetime(2026, 3, 7, 22, 0).astimezone()
        until = quiet_window_end(now, parse_hhmm("07:00"))
        assert (until.year, until.month, until.day, until.hour) == (2026, 3, 8, 7)
        assert until.utcoffset() == dt.timedelta(hours=-7)
        assert (until - now) == dt.timedelta(hours=8)
        mid = evaluate_rest(now, None, None, 10, 600)
        assert mid and mid["until"] == dt.datetime(2026, 3, 8, 0, 0).astimezone().isoformat()
        assert mid["until"].endswith("-08:00")
    finally:
        monkeypatch.undo()
        time.tzset()
        assert os.environ.get("TZ") != "America/Los_Angeles"


def test_first_seen_backfills_once(tmp_path, monkeypatch):
    import sqlite3
    from contextlib import contextmanager

    from backend import parental, sharing

    archives = tmp_path / "arch"
    archives.mkdir()
    (archives / "a.7z").write_bytes(b"x")
    monkeypatch.setattr(parental, "ARCHIVES_DIR", archives)
    conn = sqlite3.connect(":memory:", check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("CREATE TABLE app_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    conn.execute("CREATE TABLE users (id TEXT)")
    conn.execute("CREATE TABLE households (id TEXT PRIMARY KEY, name TEXT, owner_id TEXT, created_at REAL)")
    parental.init_parental(conn)
    sharing.init_sharing(conn)

    @contextmanager
    def fake_db():
        yield conn

    monkeypatch.setattr(parental, "get_db", fake_db)
    a = {"slug": "a", "archiveName": "a.7z"}
    b = {"slug": "b", "archiveName": "b.7z"}
    parental.record_first_seen([a], now=1e12)
    old = conn.execute("SELECT first_seen FROM card_first_seen WHERE card_slug='a'").fetchone()[0]
    assert old < 1e12  # the file's own time, once
    parental.record_first_seen([a, b], now=2e12)
    parental.record_first_seen([a, b], now=3e12)
    rows = {r[0]: r[1] for r in conn.execute("SELECT card_slug, first_seen FROM card_first_seen")}
    assert rows == {"a": old, "b": 2e12}  # a card seen later gets the time it appeared; nothing is rewritten
