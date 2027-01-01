"""Run with: uv run --with pytest --with-requirements backend/requirements.txt pytest backend/tests"""
import datetime as dt

from backend.digest import kid_digest, usual_hour, week_start, weekly_digest

TODAY = dt.date(2026, 12, 19)
SINCE = week_start(TODAY)


def ts(day, hour=10):
    return dt.datetime(2026, 12, day, hour).timestamp()


def play(slug, day, hour=10, sec=600.0, user="k1"):
    return {
        "userId": user, "slug": slug, "title": slug.upper(), "coverUrl": None,
        "inLibrary": True, "startedAt": ts(day, hour), "listenSec": sec,
    }


def test_week_start_is_seven_days_inclusive():
    assert dt.datetime.fromtimestamp(SINCE) == dt.datetime(2026, 12, 13)


def test_empty_kid():
    d = kid_digest([], SINCE)
    assert d["empty"] and d["plays"] == 0 and d["usualHour"] is None
    assert d["topCards"] == [] and d["newFavourites"] == []


def test_old_plays_only_is_empty():
    assert kid_digest([play("a", 1)], SINCE)["empty"]


def test_top_cards_by_listen_time_limit_three():
    plays = [play("a", 14, sec=100), play("b", 14, sec=900), play("c", 15, sec=500), play("d", 16, sec=300)]
    d = kid_digest(plays, SINCE)
    assert [c["key"] for c in d["topCards"]] == ["b", "c", "d"]
    assert d["listenSec"] == 1800 and d["plays"] == 4


def test_new_favourite_needs_three_plays_and_no_history():
    plays = [play("a", 14), play("a", 15), play("a", 16), play("b", 14), play("b", 15)]
    assert [c["key"] for c in kid_digest(plays, SINCE)["newFavourites"]] == ["a"]


def test_not_new_if_played_before_week():
    plays = [play("a", 2), play("a", 14), play("a", 15), play("a", 16)]
    assert kid_digest(plays, SINCE)["newFavourites"] == []


def test_usual_hour_weighted_by_listening():
    plays = [play("a", 14, hour=8, sec=60), play("a", 15, hour=19, sec=900), play("a", 16, hour=19, sec=900)]
    assert usual_hour(plays) == 19


def test_usual_hour_tie_earlier():
    assert usual_hour([play("a", 14, hour=20, sec=60), play("a", 15, hour=7, sec=60)]) == 7


def test_weekly_digest_includes_kids_without_plays():
    kids = [{"id": "k1", "username": "Ana"}, {"id": "k2", "username": "Bo"}]
    out = weekly_digest(kids, [play("a", 14)], TODAY)
    assert [k["username"] for k in out] == ["Ana", "Bo"]
    assert not out[0]["empty"] and out[1]["empty"]
