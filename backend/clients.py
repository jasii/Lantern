"""Work out which app and device a request came from."""
from __future__ import annotations

import re

from fastapi import Request

WEB = "Web browser"
PHONE_APP = "Lantern Android"
TV_APP = "Lantern TV"

# Order matters: most browsers also claim to be Chrome or Safari.
_BROWSERS = (
    ("Edge", r"Edg(A|iOS)?/"),
    ("Opera", r"OPR/"),
    ("Samsung Internet", r"SamsungBrowser/"),
    ("Firefox", r"Firefox/|FxiOS/"),
    ("Chrome", r"Chrome/|CriOS/"),
    ("Safari", r"Safari/"),
)
_SYSTEMS = (
    ("iPhone", r"iPhone"),
    ("iPad", r"iPad"),
    ("Android", r"Android"),
    ("Windows", r"Windows"),
    ("ChromeOS", r"CrOS"),
    ("Mac", r"Macintosh"),
    ("Linux", r"Linux"),
)


def _first(table: tuple[tuple[str, str], ...], agent: str) -> str:
    return next((name for name, pattern in table if re.search(pattern, agent)), "")


def identify_client(request: Request, session_id: str = "") -> tuple[str, str]:
    """Return (app, device) for a request to the native API; device may be empty.

    The app sends "Lantern Android/1.8.0 (Google Pixel 7)". Versions up to 1.7.0 send the
    stock Android agents instead: okhttp for API calls and Dalvik for audio.
    """
    agent = request.headers.get("user-agent", "")
    own = re.match(r"(Lantern Android|Lantern TV)/\S+ \((.*)\)$", agent)
    if own:
        return own[1], own[2][:60]
    if agent.startswith(("okhttp/", "Dalvik/")):
        model = re.search(r"; ([^;]+?) Build/", agent)
        return TV_APP if session_id.startswith("tv-") else PHONE_APP, model[1][:60] if model else ""
    browser, system = _first(_BROWSERS, agent), _first(_SYSTEMS, agent)
    return WEB, " on ".join(x for x in (browser, system) if x)
