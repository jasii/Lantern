"""What a video or playlist holds, read without downloading anything."""
from __future__ import annotations

import json
import time
from typing import Any

import runner
from links import VIDEO_ID, Link

MAX_VIDEOS = 300
LIMIT = 90
WAITS = (2.0, 3.0, 5.0)  # a person is waiting for this one
sleep = time.sleep


class ListError(Exception):
    def __init__(self, code: str, message: str, status: int) -> None:
        super().__init__(message)
        self.code, self.status = code, status


def _text(value: Any, limit: int) -> str:
    return " ".join(str(value or "").split())[:limit]


def _video(entry: dict[str, Any]) -> dict[str, Any]:
    title = _text(entry.get("title"), 300)
    live = entry.get("live_status") in ("is_live", "is_upcoming")
    availability = entry.get("availability")
    code = None
    if title == "[Private video]" or availability == "private":
        code = "private"
    elif title == "[Deleted video]":
        code = "removed"
    elif availability in ("subscriber_only", "premium_only"):
        code = "members"
    elif availability == "needs_auth":
        code = "age"
    elif live:
        code = "live"
    duration = entry.get("duration")
    return {
        "id": str(entry.get("id")), "title": title or str(entry.get("id")),
        "author": _text(entry.get("channel") or entry.get("uploader"), 200),
        "duration": int(duration) if isinstance(duration, (int, float)) and duration > 0 else None,
        "live": live, "available": code is None, "code": code,
    }


def shape(info: dict[str, Any], link: Link) -> dict[str, Any]:
    """The answer of POST /list from yt-dlp's JSON."""
    entries = info.get("entries")
    if entries is None:
        entries, kind = [info], "video"
    else:
        kind = "playlist"
    videos = [_video(e) for e in entries if isinstance(e, dict) and VIDEO_ID.fullmatch(str(e.get("id") or ""))]
    more = len(videos) > MAX_VIDEOS or (info.get("playlist_count") or 0) > MAX_VIDEOS
    pictures = info.get("thumbnails") or []
    return {
        "kind": kind, "id": link.id, "title": _text(info.get("title"), 300),
        "author": _text(info.get("channel") or info.get("uploader"), 200),
        "description": str(info.get("description") or "").strip()[:2000],
        "thumbnailUrl": info.get("thumbnail") or (pictures[-1].get("url") if pictures else None),
        "videos": videos[:MAX_VIDEOS], "more": bool(more),
    }


def arguments() -> list[str]:
    return ["-J", "--flat-playlist", "--no-warnings", "--playlist-end", str(MAX_VIDEOS + 1)]


def listing(binary: str, link: Link) -> dict[str, Any]:
    """Raises ListError."""
    for attempt in range(1, len(WAITS) + 2):
        code, out, err = runner.run(binary, arguments(), link.url, LIMIT)
        if code == 0:
            try:
                found = shape(json.loads(out), link)
            except (ValueError, AttributeError, TypeError):
                break
            if not found["videos"]:
                raise ListError("removed", "There are no videos there.", 404)
            return found
        reason = runner.classify(err)
        if reason not in runner.RETRIED or attempt > len(WAITS):
            status = {"refused": 503, "unavailable": 503, "removed": 404, "failed": 502}.get(reason, 422)
            message = "That link couldn't be read." if reason == "failed" else runner.MESSAGES[reason]
            if reason == "removed" and link.kind == "playlist":
                message = "That playlist was removed or does not exist."
            raise ListError(reason, message, status)
        sleep(runner.wait_after(attempt, WAITS))
    raise ListError("failed", "That link couldn't be read.", 502)
