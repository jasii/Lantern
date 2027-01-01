"""Chapter tracks: one track per chapter for a book that is one big audio file with chapters.

Opt-in, so older clients keep seeing one track per file. A client asks with the request header
`X-Lantern-Features: chapters` (comma separated, so more features can follow) or `?chapters=1`.

What is stored never changes: progress is always (file track number, absolute position in that file).
In chapter mode the track list shows one track per chapter, all pointing at the same file URL, with
`startSec` and `endSec` marks; positions a client sends (chapter number, seconds into the chapter) are
converted to the stored form, and positions sent back are converted the other way. An old client and a
new client on one account therefore always agree.

Only cards with exactly one file and at least two chapters are split. Cards with one file per chapter are
already one track per chapter; archive cards carry no chapter marks.

A card whose chapter tracks were rearranged (`customOrder`) keeps its stored order: chapter numbers follow that order, the
times stay those of the file.
"""
from __future__ import annotations

from typing import Any

from fastapi import Request

FEATURE_HEADER = "x-lantern-features"


def wants_chapters(request: Request) -> bool:
    if request.query_params.get("chapters") == "1":
        return True
    raw = request.headers.get(FEATURE_HEADER, "")
    return "chapters" in {part.strip().lower() for part in raw.split(",")}


def chapter_marks(card: dict[str, Any]) -> list[dict[str, Any]]:
    """The card's chapters as clean (title, start, end) marks, or [] when it is not split into chapter tracks."""
    tracks = card.get("tracks") or []
    raw = card.get("chapters") or []
    if len(tracks) != 1 or len(raw) < 2:
        return []
    file_duration = float(tracks[0].get("duration") or 0)
    marks = []
    if not card.get("customOrder"):
        raw = sorted(raw, key=lambda c: float(c.get("start") or 0))
    for c in raw:
        start = max(0.0, float(c.get("start") or 0))
        end = float(c.get("end") or 0)
        if file_duration > 0:
            end = min(end, file_duration)
        if end <= start:
            continue
        marks.append({"title": str(c.get("title") or ""), "start": start, "end": end})
    return marks if len(marks) >= 2 else []


def chapterize(card: dict[str, Any]) -> dict[str, Any]:
    """A copy of the card with one track per chapter (the card itself when it has no chapters to split)."""
    marks = chapter_marks(card)
    if not marks:
        return card
    base = card["tracks"][0]
    tracks = []
    for i, m in enumerate(marks):
        n = i + 1
        t = dict(base)
        t.update(
            {
                "num": n,
                "title": m["title"] or f"Chapter {n}",
                "duration": m["end"] - m["start"],
                "startSec": m["start"],
                "endSec": m["end"],
                "fileTrack": base.get("num", 1),
                "bytes": None,
            }
        )
        if "trackIcons" in card:  # Audiobookshelf cards: the icon picked for this displayed track
            t["iconUrl"] = card["trackIcons"].get(n)
            t["iconDefault"] = n in (card.get("trackIconDefaults") or [])
        tracks.append(t)
    out = dict(card)
    out["tracks"] = tracks
    out["chapterTracks"] = True
    return out


def to_stored(card: dict[str, Any], track_num: int, position: float) -> tuple[int, float] | None:
    """(chapter number, seconds into the chapter) -> (file track, seconds into the file).

    The position is held inside the chapter. None when the chapter number does not exist."""
    marks = chapter_marks(card)
    if not marks:
        return track_num, position
    if not 1 <= track_num <= len(marks):
        return None
    m = marks[track_num - 1]
    length = m["end"] - m["start"]
    if card.get("customOrder"):  # the very end would mean the next chapter of the file, which is shown elsewhere
        length = max(0.0, length - 0.05)
    return int(card["tracks"][0].get("num", 1)), m["start"] + min(max(0.0, position), length)


def from_stored(card: dict[str, Any], track_num: int, position: float) -> tuple[int, float]:
    """(file track, seconds into the file) -> (chapter number, seconds into the chapter)."""
    marks = chapter_marks(card)
    if not marks or track_num != int(card["tracks"][0].get("num", 1)):
        return track_num, position
    # The chapter that holds the position; in a gap the closest one that starts before it.
    before = [i for i, m in enumerate(marks) if position >= m["start"]]
    holding = [i for i in before if position < marks[i]["end"]]
    found = holding or before
    if found:
        idx = max(found, key=lambda i: marks[i]["start"])
    else:
        idx = min(range(len(marks)), key=lambda i: marks[i]["start"])
    return idx + 1, max(0.0, position - marks[idx]["start"])


def progress_out(card: dict[str, Any], progress: dict[str, Any] | None) -> dict[str, Any] | None:
    """A stored progress row as a chapter-mode client should see it."""
    if not progress:
        return progress
    marks = chapter_marks(card)
    if not marks:
        return progress
    n, pos = from_stored(card, int(progress.get("track_num") or 1), float(progress.get("position_sec") or 0))
    if n > len(marks):
        return progress
    m = marks[n - 1]
    return {**progress, "track_num": n, "position_sec": pos, "total_sec": m["end"] - m["start"]}


def finished_at(card: dict[str, Any] | None, position: float, total: float) -> bool:
    """Whether a stored place (`position` in a file `total` long) is at the end of the book: the last 2 seconds of the
    file, or, on a rearranged one-file book, of the last chapter shown."""
    if card and card.get("customOrder"):
        marks = chapter_marks(card)
        if marks:
            return marks[-1]["end"] - 2 <= position <= marks[-1]["end"] + 0.5
    return total > 0 and position >= total - 2
