"""YouTube audio, for the server admin, through the helper container (ytdl/). This server never talks to YouTube itself,
apart from fetching a video's picture from i.ytimg.com; yt-dlp runs in the helper.

`YTDL_URL` is the helper's address; empty turns YouTube off. The import is a source import (sources.py) with source_id
"youtube": the helper fetches one video at a time and its file is copied into a card draft.
"""
from __future__ import annotations

import asyncio
import json
import os
import re
import time
import urllib.parse
from pathlib import Path
from typing import Any, Awaitable, Callable

import httpx

from . import abs_import, sources

HOSTS = ("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")
VIDEO_ID = re.compile(r"[A-Za-z0-9_-]{11}")
NOT_A_LINK = "That isn't a YouTube link"
NOT_RUNNING = "yt-dlp isn't running."
SLOW = "YouTube is slow to answer. Trying again."
GONE = "That video is no longer in the list"
FAILED = "This video couldn't be downloaded."
MAX_IMPORT = 300
MAX_SECONDS = 16 * 3600  # as in ytdl/jobs.py
POLL_SECONDS = 1.0
FETCH_LIMIT = 3 * 3600  # the helper has its own limits; this is only for one that stops answering sensibly
PICTURE_HOST = "i.ytimg.com"
PICTURES_KEPT = 200
REASONS = {
    "live": "Live videos can't be added",
    "private": "This video is private",
    "removed": "This video was removed",
    "members": "This video is for members only",
    "age": "This video is age restricted",
    "too_long": "This video is longer than 16 hours",
}
STATUS_KEYS = ("version", "latest", "checkedAt", "updatedAt", "autoUpdate", "previous", "busy", "problem", "blockedUntil")

# Set by tests to a httpx.MockTransport in place of the helper.
_transport: httpx.AsyncBaseTransport | None = None
_pictures: dict[tuple[str, str], bytes] = {}


def base_url() -> str:
    return os.environ.get("YTDL_URL", "").strip().rstrip("/")


def _client(timeout: float) -> httpx.AsyncClient:
    return httpx.AsyncClient(
        base_url=base_url(), timeout=httpx.Timeout(timeout, connect=min(timeout, 3.0)), transport=_transport, trust_env=False
    )


def _answer(response: httpx.Response) -> dict[str, Any]:
    try:
        data = response.json()
    except ValueError:
        data = None
    if response.status_code >= 400:
        message = data.get("message") if isinstance(data, dict) else None
        status = response.status_code if response.status_code in (400, 404, 409, 422, 429, 502, 503) else 502
        raise sources.SourceError(str(message or "yt-dlp had a problem.")[:300], status)
    if not isinstance(data, dict):
        raise sources.SourceError("yt-dlp had a problem.")
    return data


async def call(method: str, path: str, body: dict[str, Any] | None = None, timeout: float = 30.0) -> dict[str, Any]:
    """One request to the helper. Raises SourceError (503 when it can't be reached)."""
    if not base_url():
        raise sources.SourceError(NOT_RUNNING, 503)
    try:
        async with _client(timeout) as client:
            response = await client.request(method, path, json=body)
    except (httpx.HTTPError, httpx.InvalidURL):
        raise sources.SourceError(NOT_RUNNING, 503) from None
    return _answer(response)


def status_view(helper: dict[str, Any] | None) -> dict[str, Any]:
    found = helper or {}
    return {"configured": bool(base_url()), "available": helper is not None, **{k: found.get(k) for k in STATUS_KEYS}}


async def status() -> dict[str, Any]:
    try:
        return status_view(await call("GET", "/version", timeout=3.0))
    except sources.SourceError:
        return status_view(None)


# ---------------------------------------------------------------------------
# Links, titles and pictures
# ---------------------------------------------------------------------------


def link_id(url: str) -> str:
    """The list or video id of a YouTube address, for the job and the activity log. Raises SourceError (400) otherwise.
    The helper does the full check and builds its own address."""
    text = url.strip()
    if "://" not in text:
        text = "https://" + text
    try:
        parts = urllib.parse.urlsplit(text)
        port = parts.port
    except ValueError:
        raise sources.SourceError(NOT_A_LINK, 400) from None
    host = (parts.hostname or "").lower()
    if parts.scheme not in ("http", "https") or host not in HOSTS or parts.username or parts.password or port not in (None, 80, 443):
        raise sources.SourceError(NOT_A_LINK, 400)
    query = urllib.parse.parse_qs(parts.query)
    listed = (query.get("list") or [""])[0]
    if re.fullmatch(r"[A-Za-z0-9_-]{2,64}", listed) and not listed.startswith("RD") and listed not in ("WL", "LL"):
        return listed
    last = (query.get("v") or [parts.path.rstrip("/").rsplit("/", 1)[-1]])[0]
    return last if re.fullmatch(r"[A-Za-z0-9_-]{2,70}", last) else "link"


_NOISE = re.compile(
    r"\s*[\(\[]\s*(?:official\s+)?(?:(?:music|lyrics?|hd|4k)\s+)?(?:video|audio|lyrics|visuali[sz]er)\s*[\)\]]\s*$", re.I
)


def _tidy(title: str, channel: str = "") -> str:
    """Without "(Official Video)" and the like, or "| Channel", at the end. Never empty."""
    name = re.sub(r"\s*-\s*Topic$", "", channel or "").strip()
    while True:
        shorter = _NOISE.sub("", title)
        if name:
            shorter = re.sub(rf"\s*\|\s*{re.escape(name)}\s*$", "", shorter, flags=re.I)
        shorter = shorter.strip()
        if not shorter or shorter == title:
            return title
        title = shorter


def _without_shared_start(titles: list[str]) -> list[str]:
    """Without a beginning every title shares, cut at a separator ("Show - ", "Book: ")."""
    if len(titles) < 2:
        return titles
    shared = os.path.commonprefix(titles)
    for end in sorted((m.end() for m in re.finditer(r"\s+[-–—|]\s+|:\s+", shared)), reverse=True):
        rest = [t[end:].strip() for t in titles]
        if all(rest):
            return rest
    return titles


def _reason(video: dict[str, Any]) -> str | None:
    if video.get("live"):
        return REASONS["live"]
    if not video.get("available"):
        return REASONS.get(video.get("code") or "", "Not available")
    if (video.get("duration") or 0) > MAX_SECONDS:
        return REASONS["too_long"]
    return None


async def read(url: str) -> dict[str, Any]:
    """What the address holds, titles tidied: {kind, title, author, description, videos: [...], more}. Kept 5 minutes."""
    link_id(url)
    key = "youtube:" + url.strip()
    cached = sources._cached(key)
    if cached is not None:
        return cached
    data = await call("POST", "/list", {"url": url.strip()}, timeout=240.0)
    videos = []
    for v in (data.get("videos") or [])[:MAX_IMPORT]:
        if not isinstance(v, dict) or not VIDEO_ID.fullmatch(str(v.get("id") or "")):
            continue
        author = str(v.get("author") or "")
        reason = _reason(v)
        videos.append({
            "id": v["id"], "title": _tidy(str(v.get("title") or v["id"]), author), "author": author,
            "duration": v.get("duration"), "available": reason is None, "reason": reason,
        })
    shown = [v for v in videos if v["available"]]
    for video, title in zip(shown, _without_shared_start([v["title"] for v in shown])):
        video["title"] = title
    authors = {v["author"] for v in shown if v["author"]}
    author = str(data.get("author") or "") or (authors.pop() if len(authors) == 1 else "")
    kind = "video" if data.get("kind") == "video" else "playlist"
    title = videos[0]["title"] if kind == "video" and videos else _tidy(str(data.get("title") or ""), author)
    if str(data.get("id") or "").startswith(("MPRE", "OLAK5uy_")):  # YouTube Music names an album "Album - Name"
        title = re.sub(r"^(Album|Single|EP) - (?=\S)", "", title)
    out = {
        "kind": kind, "title": title or "YouTube", "author": author,
        "description": str(data.get("description") or ""), "videos": videos, "more": bool(data.get("more")),
    }
    sources._remember(key, out)
    return out


def public_view(found: dict[str, Any]) -> dict[str, Any]:
    first = next((v["id"] for v in found["videos"] if v["available"]), None)
    return {**found, "coverUrl": f"/api/admin/youtube/thumb/{first}" if first else None}


def check_picture_url(url: str) -> urllib.parse.SplitResult:
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "https" or parts.netloc != PICTURE_HOST:
        raise sources.SourceError("That address is not allowed", 400)
    return parts


async def picture(video_id: str, name: str = "mqdefault") -> bytes | None:
    if not VIDEO_ID.fullmatch(video_id):
        return None
    key = (video_id, name)
    if key in _pictures:
        return _pictures[key]
    data = await sources.get_picture(f"https://{PICTURE_HOST}/vi/{video_id}/{name}.jpg", check_picture_url)
    if data:
        while len(_pictures) >= PICTURES_KEPT:
            _pictures.pop(next(iter(_pictures)))
        _pictures[key] = data
    return data


async def cover(url: str) -> bytes | None:
    """The card picture for an import: the large one of a video, or the small one where there is no large one."""
    video_id = url.rsplit("/", 2)[-2]
    return await picture(video_id, "maxresdefault") or await picture(video_id)


# ---------------------------------------------------------------------------
# The import (called by sources._import)
# ---------------------------------------------------------------------------


async def plan(url: str, wanted: list[str]) -> dict[str, Any]:
    """What to download, in the order of the playlist, as sources._plan returns it."""
    found = await read(url)
    listed = {v["id"]: v for v in found["videos"]}
    ids = [i for i in listed if i in set(wanted)]
    ids += [i for i in dict.fromkeys(wanted) if i not in listed]
    files = []
    for video_id in ids:
        video = listed.get(video_id)
        if video and video["available"]:
            files.append({"key": video_id, "title": video["title"], "size": 0, "ext": ".m4a"})
        else:
            files.append({"key": video_id, "title": video["title"] if video else video_id, "error": video["reason"] if video else GONE})
    first = next((f["key"] for f in files if not f.get("error")), None)
    return {
        "title": found["title"], "author": found["author"], "description": found["description"], "language": "",
        "coverUrl": f"https://{PICTURE_HOST}/vi/{first}/mqdefault.jpg" if first else None,
        "order": ids, "files": files,
    }


async def _copy(fetch_id: str, target: Path, budget: int, cancelled: Callable[[], bool]) -> int:
    limit = min(sources.FILE_MAX, budget)
    size = 0
    try:
        async with _client(60.0) as client, client.stream("GET", f"/fetch/{fetch_id}/file") as response:
            if response.status_code != 200:
                raise sources.SourceError(FAILED)
            with target.open("wb") as out:
                async for chunk in response.aiter_bytes(256 * 1024):
                    size += len(chunk)
                    if size > limit:
                        raise sources.SourceError("That audio is too large to import", 413)
                    if cancelled():
                        raise sources._Cancelled
                    out.write(chunk)
    except httpx.HTTPError:
        raise sources.SourceError(NOT_RUNNING, 503) from None
    return size


def downloader(job_id: str) -> Callable[..., Awaitable[int]]:
    """Has the helper fetch one video, waits for it, and copies the file into `target`; returns its size."""

    async def download(f: dict[str, Any], target: Path, budget: int, cancelled: Callable[[], bool]) -> int:
        fetch_id = str((await call("POST", "/fetch", {"videoId": f["key"]})).get("fetchId") or "")
        if not re.fullmatch(r"[0-9a-f]{8,64}", fetch_id):
            raise sources.SourceError(FAILED)
        try:
            end = time.monotonic() + FETCH_LIMIT
            misses = 0
            while True:
                if cancelled():
                    raise sources._Cancelled
                if time.monotonic() > end:
                    raise sources.SourceError(FAILED)
                try:
                    view = await call("GET", f"/fetch/{fetch_id}", timeout=10.0)
                    misses = 0
                except sources.SourceError as exc:
                    misses += 1
                    if exc.status == 404:  # the helper was restarted
                        raise sources.SourceError(FAILED) from None
                    if misses >= 5:
                        raise
                    view = {}
                state = view.get("status")
                if state == "done":
                    break
                if state == "error":
                    raise sources.SourceError(str(view.get("message") or FAILED)[:300])
                if state == "waiting":
                    abs_import._notes[job_id] = SLOW
                elif state:
                    abs_import._notes.pop(job_id, None)
                await asyncio.sleep(POLL_SECONDS)
            return await _copy(fetch_id, target, budget, cancelled)
        finally:
            abs_import._notes.pop(job_id, None)
            try:  # cancels it there too, or clears the file away
                await call("DELETE", f"/fetch/{fetch_id}", timeout=10.0)
            except sources.SourceError:
                pass

    return download
