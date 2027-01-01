"""Running yt-dlp, and what its complaints mean. Its own words are never passed on."""
from __future__ import annotations

import os
import random
import signal
import subprocess
import sys
import threading
import time
from typing import Callable

# No JavaScript runtime and no forced player: the one player that needs neither is the one that answers.
BASE_ARGS = ("--ignore-config", "--no-plugin-dirs", "--no-js-runtimes", "--no-cache-dir", "--socket-timeout", "15")
TRIES = 8
WAITS = (4.0, 8.0, 15.0, 20.0, 30.0)
REFUSED = "YouTube is refusing downloads right now. Try again later."
MESSAGES = {
    "refused": REFUSED,
    "refusing": REFUSED,
    "private": "This video is private.",
    "removed": "This video was removed or does not exist.",
    "age": "This video is age restricted.",
    "members": "This video is for members only.",
    "live": "Live and upcoming videos can't be added.",
    "unavailable": "YouTube says this video isn't available. Try again in a few minutes.",
    "region": "This video isn't available in this country.",
    "too_long": "This video is longer than 16 hours.",
    "failed": "This video couldn't be downloaded.",
}
# In order: the first that matches wins (a refusal to confirm age is not the random refusal).
_SIGNS = (
    ("age", ("confirm your age", "age-restricted", "age restricted", "inappropriate for some users")),
    ("members", ("members-only", "channel's members", "join this channel")),
    ("private", ("private video", "video is private", "playlist is private")),
    ("region", ("in your country", "geo restrict", "geo-restrict")),
    ("live", ("live event", "premieres in", "premiere will begin", "is live")),
    ("refused", ("not a bot", "http error 403", "http error 429", "try again later")),
    ("removed", ("has been removed", "video unavailable", "video is unavailable", "no longer available", "does not exist", "been terminated")),
    # Said at random about videos that play fine, much like a refusal, and also about ones that never will.
    ("unavailable", ("video is not available", "video isn't available")),
)
# How often each of these is tried in all; anything else is final at once.
RETRIED = {"refused": TRIES, "unavailable": 4}


def classify(stderr: str) -> str:
    errors = "\n".join(line for line in stderr.splitlines() if line.startswith("ERROR")) or stderr
    errors = errors.lower().replace("’", "'")
    return next((code for code, signs in _SIGNS if any(s in errors for s in signs)), "failed")


def command(binary: str, args: list[str], url: str) -> list[str]:
    return [sys.executable, binary, *BASE_ARGS, *args, "--", url]


def kill(process: subprocess.Popen) -> None:
    """The whole process group, ffmpeg included."""
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass


def run(
    binary: str, args: list[str], url: str, limit: float, cancel: threading.Event | None = None,
    on_line: Callable[[str], None] | None = None, cwd: str | None = None,
) -> tuple[int, str, str]:
    """(exit code, stdout, stderr). Killed after `limit` seconds or when `cancel` is set (exit code -9)."""
    env = {"PATH": os.environ.get("PATH", ""), "HOME": "/tmp", "LANG": "C.UTF-8", "PYTHONDONTWRITEBYTECODE": "1"}
    process = subprocess.Popen(
        command(binary, args, url), stdout=subprocess.PIPE, stderr=subprocess.PIPE, stdin=subprocess.DEVNULL,
        text=True, errors="replace", env=env, cwd=cwd, start_new_session=True,
    )
    out: list[str] = []
    err: list[str] = []

    def drain(stream, into: list[str], listener) -> None:
        for line in stream:
            into.append(line)
            del into[:-2000]
            if listener:
                listener(line)

    readers = [
        threading.Thread(target=drain, args=(process.stdout, out, on_line), daemon=True),
        threading.Thread(target=drain, args=(process.stderr, err, None), daemon=True),
    ]
    for reader in readers:
        reader.start()
    end = time.monotonic() + limit
    try:
        while process.poll() is None:
            if (cancel and cancel.is_set()) or time.monotonic() > end:
                kill(process)
                break
            time.sleep(0.1)
        process.wait()
    finally:
        kill(process)  # nothing it started may outlive it
    for reader in readers:
        reader.join(5)
    return process.returncode, "".join(out), "".join(err)


def wait_after(tries: int, waits: tuple[float, ...] = WAITS) -> float:
    return waits[min(tries, len(waits)) - 1] * random.uniform(0.85, 1.15)
