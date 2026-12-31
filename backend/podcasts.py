"""Podcasts: search, reading a feed, and the list of files an import downloads.

Every request goes through `sources.fetch` with `check_url` below: https only (an http:// feed, picture or audio address is
rewritten to https first), port 443 only, no user info, and the public-address rule on every hop. Any public host is allowed.
Caps: feed 10 MB, picture 10 MB, one audio file 1 GB, 300 files / 4 GB per card.

A feed address can hold a private token. It is never logged, never put in an error message or activity details, and never
in anything a job shows.
"""
from __future__ import annotations

import re
import datetime as dt
import email.utils
import hashlib
import urllib.parse
import xml.etree.ElementTree as ET
from typing import Any
from xml.parsers import expat

from . import cards_create, sources
from .sources import SourceError

SEARCH_URL = "https://itunes.apple.com/search"
FEED_MAX = 10 * 1024 ** 2
MAX_EPISODES = 500
MAX_IMPORT = 50
NOTE_MAX = 300
NOT_A_FEED = "That isn't a podcast feed"
GONE = "That episode is no longer in the feed"
# What audio may be served as, on top of the free sources' types; ffprobe checks every file anyway.
AUDIO_TYPES = (*sources.AUDIO_TYPES, "binary/octet-stream", "video/mp4")
_ITUNES = "{http://www.itunes.com/dtds/podcast-1.0.dtd}"
_TYPE_EXT = {"audio/mp4": ".m4a", "audio/x-m4a": ".m4a", "audio/aac": ".aac", "audio/ogg": ".ogg", "audio/opus": ".opus",
             "audio/flac": ".flac", "audio/wav": ".wav", "audio/x-wav": ".wav"}


# Feeds give a language code; a card shows its name. The names are the ones the details page offers.
LANGUAGES = {
    "en": "English", "es": "Spanish", "fr": "French", "de": "German", "it": "Italian", "pt": "Portuguese", "nl": "Dutch",
    "zh": "Chinese", "ja": "Japanese", "ko": "Korean", "ar": "Arabic", "hi": "Hindi",
}


def language_name(code: str) -> str:
    """"en-us" -> "English"; anything unknown stays as the feed wrote it."""
    return LANGUAGES.get(re.split(r"[-_]", code.strip().lower())[0], code)


def check_url(url: str) -> urllib.parse.SplitResult:
    """The address to ask for (always https), or SourceError."""
    try:
        parts = urllib.parse.urlsplit((url or "").strip())
        port = parts.port
    except ValueError:
        raise SourceError("That address is not allowed", 400) from None
    scheme = parts.scheme.lower()
    host = parts.hostname or ""
    if scheme == "http" and port in (None, 80, 443):
        parts, port = parts._replace(scheme="https", netloc=parts.netloc.removesuffix(":80")), None if port == 80 else port
    elif scheme != "https":
        raise SourceError("That address is not allowed", 400)
    if parts.username is not None or parts.password is not None or port not in (None, 443) or not host:
        raise SourceError("That address is not allowed", 400)
    return parts._replace(fragment="")


def clean_url(url: str) -> str | None:
    try:
        return check_url(url).geturl()
    except SourceError:
        return None


def feed_key(url: str) -> str:
    """A name for a feed that says nothing about its address."""
    return hashlib.sha256(url.encode()).hexdigest()[:16]


# ---------------------------------------------------------------------------
# Search
# ---------------------------------------------------------------------------


async def search(query: str) -> dict[str, Any]:
    """{results} from Apple's public podcast search."""
    words = " ".join((query or "").split())[:100]
    if not words:
        raise SourceError("Type something to search for", 400)
    key = f"podcast-search|{words.casefold()}"
    cached = sources._cached(key)
    if cached is not None:
        return cached
    params = [("media", "podcast"), ("entity", "podcast"), ("limit", "25"), ("explicit", "No"), ("term", words)]
    data = await sources.get_json(SEARCH_URL, params, check=check_url)
    found = data.get("results") if isinstance(data, dict) else None
    if not isinstance(found, list):
        raise SourceError("The source sent an answer that could not be read")
    results = []
    for item in found:
        if not isinstance(item, dict):
            continue
        feed = clean_url(str(item.get("feedUrl") or ""))
        if not feed:
            continue
        results.append(
            {
                "id": str(item.get("collectionId") or item.get("trackId") or feed_key(feed)),
                "feedUrl": feed,
                "title": sources._text(item.get("collectionName"), 200),
                "author": sources._text(item.get("artistName"), 200),
                "coverUrl": clean_url(str(item.get("artworkUrl600") or item.get("artworkUrl100") or "")),
                "episodeCount": sources._int(item.get("trackCount")),
                "language": sources._text(item.get("language"), 50),
            }
        )
    out = {"results": results}
    sources._remember(key, out)
    return out


# ---------------------------------------------------------------------------
# The feed
# ---------------------------------------------------------------------------


class _Declared(Exception):
    pass


def _refuse(*_args: Any) -> None:
    raise _Declared


def _tree(raw: bytes) -> ET.Element:
    """The parsed document. One with a DOCTYPE or ENTITY declaration is refused before ElementTree sees it."""
    try:
        first = expat.ParserCreate()
        first.StartDoctypeDeclHandler = _refuse
        first.EntityDeclHandler = _refuse
        first.Parse(raw, True)
        return ET.fromstring(raw)
    except (_Declared, expat.ExpatError, ET.ParseError, ValueError, LookupError):
        raise SourceError(NOT_A_FEED, 422) from None


def _first(node: ET.Element, *tags: str) -> str:
    for tag in tags:
        text = node.findtext(tag)
        if text and text.strip():
            return text.strip()
    return ""


def _seconds(value: str) -> int | None:
    try:
        parts = [float(p) for p in value.strip().split(":")]
        if not 1 <= len(parts) <= 3:
            return None
        total = 0.0
        for part in parts:
            total = total * 60 + part
        return int(total) if 0 < total < 1e7 else None
    except (ValueError, OverflowError):
        return None


def _date(value: str) -> int | None:
    if not value:
        return None
    try:
        when = email.utils.parsedate_to_datetime(value)
    except (ValueError, TypeError, IndexError, OverflowError):
        try:
            when = dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
        except ValueError:
            return None
    try:
        return int((when if when.tzinfo else when.replace(tzinfo=dt.timezone.utc)).timestamp())
    except (ValueError, OverflowError, OSError):
        return None


def _episode(item: ET.Element) -> dict[str, Any] | None:
    enclosure = item.find("enclosure")
    if enclosure is None:
        return None
    url = clean_url(enclosure.get("url") or "")
    if not url:
        return None
    kind = (enclosure.get("type") or "").split(";")[0].strip().lower()
    suffix = urllib.parse.urlsplit(url).path.rsplit("/", 1)[-1].lower()
    suffix = suffix[suffix.rfind("."):] if "." in suffix else ""
    if not (kind.startswith("audio/") or suffix in cards_create.AUDIO_EXTENSIONS):
        return None
    ext = suffix if suffix in cards_create.AUDIO_EXTENSIONS else _TYPE_EXT.get(kind, ".mp3")
    guid = _first(item, "guid") or url
    size = sources._int(enclosure.get("length"))
    return {
        "id": hashlib.sha256(guid.encode("utf-8", "replace")).hexdigest()[:16],
        "title": sources._text(_first(item, "title", _ITUNES + "title"), 200) or "Episode",
        "date": _date(_first(item, "pubDate", "{http://purl.org/dc/elements/1.1/}date")),
        "duration": _seconds(_first(item, _ITUNES + "duration")),
        "size": size or None,
        "description": sources._text(_first(item, _ITUNES + "summary", "description", _ITUNES + "subtitle"), NOTE_MAX),
        "url": url,
        "ext": ext,
    }


def parse_feed(raw: bytes, feed_url: str) -> dict[str, Any]:
    """{title, author, description, language, coverUrl, episodes (newest first, with url and ext), more}."""
    root = _tree(raw)
    channel = root.find("channel") if root.tag == "rss" else None
    if channel is None:
        raise SourceError(NOT_A_FEED, 422)
    seen: set[str] = set()
    episodes = []
    for item in channel.findall("item"):
        episode = _episode(item)
        if episode and episode["id"] not in seen:
            seen.add(episode["id"])
            episodes.append(episode)
    if not episodes:
        raise SourceError("That podcast has no episodes", 404)
    # Newest first; ones with no date keep the feed's order, after the dated ones.
    episodes.sort(key=lambda e: (e["date"] is None, -(e["date"] or 0)))
    image = channel.find(_ITUNES + "image")
    cover = clean_url((image.get("href") if image is not None else "") or _first(channel, "image/url"))
    return {
        "title": sources._text(_first(channel, "title"), 200),
        "author": sources._text(_first(channel, _ITUNES + "author", "author", "managingEditor"), 200),
        "description": sources._text(_first(channel, "description", _ITUNES + "summary")),
        "language": language_name(sources._text(_first(channel, "language"), 50)),
        "coverUrl": None if cover == feed_url else cover,
        "episodes": episodes[:MAX_EPISODES],
        "more": len(episodes) > MAX_EPISODES,
    }


async def read_feed(url: str, fresh: bool = False) -> dict[str, Any]:
    """The feed at `url` (an address already passed through check_url), kept for 5 minutes unless `fresh`."""
    url = check_url(url).geturl()
    key = "podcast-feed|" + hashlib.sha256(url.encode()).hexdigest()
    cached = None if fresh else sources._cached(key)
    if cached is not None:
        return cached
    async with sources._client() as client:
        async with sources.fetch(client, url, check=check_url) as response:
            if response.status_code != 200:
                raise SourceError(f"The source answered with an error ({response.status_code})")
            try:
                raw = await sources._read_capped(response, FEED_MAX)
            except sources.httpx.HTTPError:
                raise SourceError("The source could not be reached") from None
    feed = parse_feed(raw, url)
    sources._remember(key, feed)
    return feed


def public_view(feed: dict[str, Any]) -> dict[str, Any]:
    keys = ("id", "title", "date", "duration", "size", "description")
    return {**feed, "episodes": [{k: e[k] for k in keys} for e in feed["episodes"]]}


def files_for(feed: dict[str, Any], wanted: list[str], titles: dict[str, str] | None = None) -> list[dict[str, Any]]:
    """The import's file list for these episode ids, oldest first. One that is not in the feed comes with `error`."""
    by_id = {e["id"]: e for e in feed["episodes"]}
    found = [e for e in reversed(feed["episodes"]) if e["id"] in set(wanted)]
    files = [{"key": e["id"], "url": e["url"], "title": e["title"], "size": 0, "ext": e["ext"]} for e in found]
    files += [
        {"key": k, "title": (titles or {}).get(k) or "Episode", "error": GONE} for k in dict.fromkeys(wanted) if k not in by_id
    ]
    return files
