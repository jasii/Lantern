"""Keeping yt-dlp fresh: download the latest release, check it, try it, and only then use it. One step back is kept."""
from __future__ import annotations

import hashlib
import json
import os
import random
import re
import shutil
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable

import listing
import runner

LATEST_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
RELEASE = "https://github.com/yt-dlp/yt-dlp/releases/download/{}/{}"
HOSTS = ("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
MAX_DOWNLOAD = 60 * 1024 ** 2
VERSION = re.compile(r"\d{4}\.\d{2}\.\d{2}(\.\d+)?")
# Public and long lived: a Blender Foundation playlist and film.
TEST_LIST = "https://www.youtube.com/playlist?list=PL6B3937A5D230E335"
TEST_VIDEO = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
FIRST_CHECK = (180, 420)
EVERY = 24 * 3600


def _allowed(url: str) -> None:
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "https" or parts.hostname not in HOSTS or parts.port not in (None, 443) or parts.username:
        raise urllib.error.URLError("address not allowed")


class _Redirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        _allowed(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def download(url: str) -> bytes:
    """https from GitHub and its download hosts only."""
    _allowed(url)
    request = urllib.request.Request(url, headers={"User-Agent": "ytdl-helper"})
    with urllib.request.build_opener(_Redirects).open(request, timeout=30) as response:
        data = response.read(MAX_DOWNLOAD + 1)
    if len(data) > MAX_DOWNLOAD:
        raise ValueError("too large")
    return data


def _key(version: str) -> tuple[int, ...]:
    return tuple(int(p) for p in version.split("."))


class Versions:
    """`run_lock` is the fetches' lock: the active version only changes while nothing is being fetched."""

    def __init__(self, data: Path, bundled: Path, run_lock: threading.Lock, fetch=download, run=runner.run) -> None:
        self.data, self.bundled, self.run_lock, self.fetch, self.run = data, bundled, run_lock, fetch, run
        self.sleep = time.sleep
        self.busy: str | None = None
        self.lock = threading.Lock()
        self.wake = threading.Event()
        self.state: dict[str, Any] = {
            "active": None, "previous": None, "latest": None, "checkedAt": None, "updatedAt": None,
            "autoUpdate": True, "problem": None, "skip": [],
        }
        data.mkdir(parents=True, exist_ok=True)
        try:
            self.state.update(json.loads((data / "state.json").read_text(encoding="utf-8")))
        except (OSError, ValueError):
            pass
        shutil.rmtree(data / "download", ignore_errors=True)
        self.bundled_version = self.version_of(bundled) or ""
        self._drop_broken()

    def path(self, version: str | None) -> Path:
        return self.data / "versions" / version / "yt-dlp" if version and version != self.bundled_version else self.bundled

    def binary(self) -> str:
        return str(self.path(self.state["active"]))

    def version(self) -> str:
        return self.state["active"] or self.bundled_version

    def version_of(self, binary: Path) -> str | None:
        if not binary.is_file():
            return None
        status, out, _err = self.run(str(binary), ["--version"], "", 60)
        return out.strip() if status == 0 and VERSION.fullmatch(out.strip()) else None

    def _drop_broken(self) -> None:
        """Falls back to the bundled one when the active version does not start, or the image now bundles a newer one."""
        active = self.state["active"]
        if active is None:
            return
        older = self.bundled_version and VERSION.fullmatch(active) and _key(active) < _key(self.bundled_version)
        if (older and active not in self.state.get("chosen", [])) or active == self.bundled_version:
            self._save(active=None)
        elif self.version_of(self.path(active)) != active:
            self._save(active=None, problem=f"Version {active} didn't start, so {self.bundled_version} is in use.")

    def _save(self, **values: Any) -> None:
        with self.lock:
            self.state.update(values)
            tmp = self.data / "state.tmp"
            tmp.write_text(json.dumps(self.state), encoding="utf-8")
            os.replace(tmp, self.data / "state.json")

    def view(self) -> dict[str, Any]:
        s = self.state
        return {
            "version": self.version(), "latest": s["latest"], "checkedAt": s["checkedAt"], "updatedAt": s["updatedAt"],
            "autoUpdate": s["autoUpdate"], "previous": s["previous"], "busy": self.busy, "problem": s["problem"],
        }

    def set_auto(self, enabled: bool) -> None:
        self._save(autoUpdate=bool(enabled))

    def begin(self, what: str) -> bool:
        """Claims the one busy slot."""
        with self.lock:
            if self.busy:
                return False
            self.busy = what
            return True

    def start(self, what: str) -> bool:
        """update or rollback in the background; False when one is already going."""
        if not self.begin(what):
            return False

        def work() -> None:
            try:
                (self.update if what == "update" else self.rollback)()
            finally:
                self.busy = None

        threading.Thread(target=work, daemon=True).start()
        return True

    def rollback(self) -> None:
        previous, current = self.state["previous"], self.version()
        if not previous or (previous != self.bundled_version and not self.path(previous).is_file()):
            return
        with self.run_lock:  # waits for the fetch that is going
            self._save(
                active=None if previous == self.bundled_version else previous, previous=None, problem=None,
                updatedAt=time.time(), skip=sorted({*self.state["skip"], current}), chosen=[previous],
            )

    def update(self) -> None:
        try:
            self._update()
        except Exception as exc:
            print(f"[warn] Update check failed: {type(exc).__name__}", flush=True)
            self._save(checkedAt=time.time(), problem="Couldn't check for a new version.")

    def _update(self) -> None:
        tag = str(json.loads(self.fetch(LATEST_API)).get("tag_name") or "")
        if not VERSION.fullmatch(tag):
            raise ValueError("bad version")
        current = self.version()
        self._save(latest=tag, checkedAt=time.time())
        if tag in self.state["skip"] or (current and _key(tag) <= _key(current)):
            self._save(problem=None)
            return
        folder = self.data / "download"
        shutil.rmtree(folder, ignore_errors=True)
        folder.mkdir(parents=True)
        candidate = folder / "yt-dlp"
        try:
            binary = self.fetch(RELEASE.format(tag, "yt-dlp"))
            sums = self.fetch(RELEASE.format(tag, "SHA2-256SUMS")).decode("ascii", "replace")
            wanted = next((line.split()[0] for line in sums.splitlines() if line.split()[1:] == ["yt-dlp"]), "")
            if hashlib.sha256(binary).hexdigest() != wanted:
                self._save(problem=f"Version {tag} didn't match its checksum, so {current} is still in use.")
                return
            candidate.write_bytes(binary)
            failure = "version" if self.version_of(candidate) != tag else self.test(str(candidate))
            if failure == "refused" and self.test(self.binary()) == "refused":
                failure = None  # YouTube is refusing both alike
            if failure:
                self._save(problem=f"Version {tag} didn't work, so {current} is still in use.")
                return
            with self.run_lock:
                target = self.data / "versions" / tag
                target.mkdir(parents=True, exist_ok=True)
                os.replace(candidate, target / "yt-dlp")
                self._save(active=tag, previous=current or None, updatedAt=time.time(), problem=None, chosen=[])
                for old in (self.data / "versions").iterdir():
                    if old.name not in (tag, current):
                        shutil.rmtree(old, ignore_errors=True)
        finally:
            shutil.rmtree(folder, ignore_errors=True)

    def test(self, binary: str) -> str | None:
        """None when it lists a playlist and finds a video's audio; else the code of what went wrong."""
        checks = (
            (["--flat-playlist", "-J", "--no-warnings", "--playlist-end", "3"], TEST_LIST),
            (["--no-playlist", "--no-warnings", "-f", "140/ba[ext=m4a]/ba", "--print", "id"], TEST_VIDEO),
        )
        for args, url in checks:
            for tries in range(1, runner.TRIES + 1):
                status, out, err = self.run(binary, args, url, listing.LIMIT)
                if status == 0 and out.strip():
                    break
                reason = runner.classify(err)
                if tries >= runner.RETRIED.get(reason, 0):
                    return reason
                self.sleep(runner.wait_after(tries))
        return None

    def daily(self) -> None:
        """Checks a few minutes after the start, then every day, while auto-update is on."""
        delay = random.uniform(*FIRST_CHECK)
        while True:
            self.wake.wait(delay)
            delay = EVERY + random.uniform(-3600, 3600)
            if self.state["autoUpdate"] and self.begin("update"):
                try:
                    self.update()
                finally:
                    self.busy = None
