"""Turns what a person pasted into an address this helper built itself. A pasted address is never passed on."""
from __future__ import annotations

import re
import urllib.parse
from dataclasses import dataclass

HOSTS = ("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")
VIDEO_ID = re.compile(r"[A-Za-z0-9_-]{11}")
LIST_ID = re.compile(r"[A-Za-z0-9_-]{2,64}")
ALBUM_ID = re.compile(r"MPRE[A-Za-z0-9_-]{2,64}")
NOT_A_LINK = "That isn't a YouTube link"
PRIVATE_LISTS = "Watch later and liked videos are private, so they can't be read."
CHANNELS = "Channels aren't supported. Paste a link to a video or a playlist."
MIX = "That is an endless mix. Paste a link to a video or a playlist."


class LinkError(Exception):
    def __init__(self, message: str, status: int = 400) -> None:
        super().__init__(message)
        self.status = status


@dataclass(frozen=True)
class Link:
    kind: str  # "video" or "playlist"
    id: str
    url: str


def video(video_id: str) -> Link:
    return Link("video", video_id, f"https://www.youtube.com/watch?v={video_id}")


def _playlist(list_id: str) -> Link:
    if list_id in ("WL", "LL"):
        raise LinkError(PRIVATE_LISTS, 422)
    if not LIST_ID.fullmatch(list_id):
        raise LinkError(NOT_A_LINK)
    if list_id.startswith("RD"):
        raise LinkError(MIX, 422)
    return Link("playlist", list_id, f"https://www.youtube.com/playlist?list={list_id}")


def parse(text: str) -> Link:
    """The video or playlist a YouTube address names. Raises LinkError."""
    text = (text or "").strip()
    if not text or len(text) > 2000 or any(c.isspace() or ord(c) < 32 for c in text):
        raise LinkError(NOT_A_LINK)
    if "://" not in text:
        text = "https://" + text
    try:
        parts = urllib.parse.urlsplit(text)
        port = parts.port
    except ValueError:
        raise LinkError(NOT_A_LINK) from None
    host = (parts.hostname or "").lower()
    if parts.scheme not in ("http", "https") or host not in HOSTS or parts.username or parts.password or port not in (None, 80, 443):
        raise LinkError(NOT_A_LINK)
    query = urllib.parse.parse_qs(parts.query)
    list_id = (query.get("list") or [""])[0]
    path = [p for p in parts.path.split("/") if p]
    head = path[0] if path else ""
    found = ""
    if host == "youtu.be":
        found = head if len(path) == 1 else ""
    elif head == "watch" and len(path) == 1:
        found = (query.get("v") or [""])[0]
    elif head in ("shorts", "live", "embed") and len(path) == 2:
        found, list_id = path[1], ""
    elif head == "playlist" and len(path) == 1 and list_id:
        return _playlist(list_id)
    elif head == "browse" and len(path) == 2 and host == "music.youtube.com" and ALBUM_ID.fullmatch(path[1]):
        return Link("playlist", path[1], f"https://music.youtube.com/browse/{path[1]}")
    elif head.startswith("@") or head in ("channel", "c", "user"):
        raise LinkError(CHANNELS, 422)
    if not VIDEO_ID.fullmatch(found):
        raise LinkError(NOT_A_LINK)
    if list_id and list_id not in ("WL", "LL") and not list_id.startswith("RD"):
        return _playlist(list_id)
    return video(found)
