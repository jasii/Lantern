"""Player layouts: which controls the player screen shows for a profile.

A layout is a preset name plus boolean flags. Presets are only flag sets: the stored value is the preset
and any flags that differ from it. Hiding a control is a UI choice, not a security rule, so the server
only validates and stores the value (in `user_prefs` under `player_layout`) and resolves it for clients.
"""
from __future__ import annotations

import json
import sqlite3
from typing import Any

from fastapi import HTTPException

PREF_KEY = "player_layout"
MAX_STORED = 2048

FLAGS = (
    "showScrubber",
    "canSeek",
    "showPrevNext",
    "showVolume",
    "showSpeed",
    "showRepeat",
    "showSleep",
    "showTrackList",
    "showTrackIcon",
)

_STANDARD = {f: True for f in FLAGS}

PRESETS: dict[str, dict[str, bool]] = {
    "standard": dict(_STANDARD),
    "simple": {**_STANDARD, "canSeek": False, "showVolume": False, "showSpeed": False, "showRepeat": False, "showSleep": False, "showTrackList": False},
    "driving": {
        **_STANDARD,
        "showScrubber": False,
        "canSeek": False,
        "showVolume": False,
        "showSpeed": False,
        "showRepeat": False,
        "showSleep": False,
        "showTrackList": False,
        "showTrackIcon": False,
    },
    "bedtime": {**_STANDARD, "canSeek": False, "showPrevNext": False, "showSpeed": False, "showRepeat": False, "showTrackList": False, "showVolume": False},
    "custom": dict(_STANDARD),
}
DEFAULT_PRESET = "standard"


def clean(body: Any) -> dict[str, Any]:
    """Validate a layout sent by a client: 400 on a bad preset or flag value; unknown keys are dropped."""
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="Player layout must be an object")
    preset = body.get("preset", DEFAULT_PRESET)
    if not isinstance(preset, str) or preset not in PRESETS:
        raise HTTPException(status_code=400, detail=f"Unknown preset: {preset}")
    out: dict[str, Any] = {"preset": preset}
    for flag in FLAGS:
        if flag in body:
            if not isinstance(body[flag], bool):
                raise HTTPException(status_code=400, detail=f"{flag} must be true or false")
            out[flag] = body[flag]
    return out


def resolve(raw: Any) -> dict[str, Any]:
    """The full layout for a stored value (a JSON string, a dict or nothing): preset defaults plus overrides."""
    data: Any = raw
    if isinstance(raw, (str, bytes)):
        try:
            data = json.loads(raw)
        except ValueError:
            data = None
    if not isinstance(data, dict):
        data = {}
    preset = data.get("preset")
    if not isinstance(preset, str) or preset not in PRESETS:
        preset = DEFAULT_PRESET
    out: dict[str, Any] = {"preset": preset, **PRESETS[preset]}
    for flag in FLAGS:
        if isinstance(data.get(flag), bool):
            out[flag] = data[flag]
    return out


def get_layout(db: sqlite3.Connection, user_id: str) -> dict[str, Any]:
    row = db.execute("SELECT value FROM user_prefs WHERE user_id = ? AND key = ?", (user_id, PREF_KEY)).fetchone()
    return resolve(row["value"] if row else None)


def set_layout(db: sqlite3.Connection, user_id: str, body: Any) -> dict[str, Any]:
    """Validate, store and return the resolved layout."""
    value = json.dumps(clean(body), separators=(",", ":"))
    if len(value) > MAX_STORED:
        raise HTTPException(status_code=400, detail="Player layout is too large")
    db.execute(
        "INSERT INTO user_prefs (user_id, key, value) VALUES (?, ?, ?) ON CONFLICT(user_id, key) DO UPDATE SET value = excluded.value",
        (user_id, PREF_KEY, value),
    )
    return resolve(value)
