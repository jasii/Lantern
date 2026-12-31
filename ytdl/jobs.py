"""Fetching audio: one video at a time, slowly, with refusals tried again."""
from __future__ import annotations

import json
import queue
import shutil
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Callable

import links
import runner

# YouTube's m4a is about 58 MB an hour, so this is also about as much as fits in MAX_BYTES.
MAX_SECONDS = 16 * 3600
MAX_BYTES = 1024 ** 3
LIMIT = 60 * 60
KEEP = 3600
GAP = 2.0
MAX_QUEUED = 20
BREAKER_VIDEOS = 3
BREAKER_SECONDS = 600
_DONE = ("done", "error")


def arguments(folder: Path, sponsorblock: bool) -> list[str]:
    args = [
        "--no-playlist", "--no-simulate", "--no-warnings", "-f", "140/ba[ext=m4a]/ba", "-x", "--audio-format", "m4a",
        "--embed-chapters", "--embed-metadata", "--max-filesize", "1G",
        "--match-filters", f"live_status!=?is_live & live_status!=?is_upcoming & duration<=?{MAX_SECONDS}",
        "--print-to-file", "pre_process:%(.{title,channel,uploader,duration,live_status})j", str(folder / "info.json"),
        "--progress", "--newline", "--progress-template", "download:PCT %(progress._percent_str)s",
        "-o", str(folder / "audio.%(ext)s"),
    ]
    if sponsorblock:
        args += ["--sponsorblock-remove", "sponsor,selfpromo,interaction"]
    return args


class Busy(Exception):
    pass


class Fetches:
    """`binary` gives the yt-dlp to run. `run_lock` is held while one video is being fetched, so it is never swapped mid-way."""

    def __init__(self, work: Path, binary: Callable[[], str], run_lock: threading.Lock, run=runner.run) -> None:
        self.work, self.binary, self.run_lock, self.run = work, binary, run_lock, run
        self.clock = time.monotonic
        self.sleep = lambda event, seconds: event.wait(seconds)
        self.items: dict[str, dict[str, Any]] = {}
        self.lock = threading.Lock()
        self.queue: queue.Queue[str] = queue.Queue()
        self.last_end = -GAP
        self.refusals = 0  # different videos in a row that used up their tries
        self.refused_ids: set[str] = set()
        self.blocked_until = 0.0
        shutil.rmtree(work, ignore_errors=True)
        work.mkdir(parents=True, exist_ok=True)

    def start(self) -> None:
        threading.Thread(target=self._worker, daemon=True).start()

    def add(self, video_id: str) -> str:
        if not links.VIDEO_ID.fullmatch(video_id or ""):
            raise links.LinkError(links.NOT_A_LINK)
        self.sweep()
        with self.lock:
            if sum(i["status"] not in _DONE for i in self.items.values()) >= MAX_QUEUED:
                raise Busy
            fetch_id = uuid.uuid4().hex
            self.items[fetch_id] = {
                "videoId": video_id, "status": "queued", "percent": 0, "tries": 0, "title": "", "author": "", "size": 0,
                "code": None, "message": None, "cancel": threading.Event(), "finished": None,
            }
        self.queue.put(fetch_id)
        return fetch_id

    def view(self, fetch_id: str) -> dict[str, Any] | None:
        with self.lock:
            item = self.items.get(fetch_id)
            return {k: v for k, v in item.items() if k not in ("cancel", "finished", "videoId")} if item else None

    def file(self, fetch_id: str) -> Path | None:
        with self.lock:
            item = self.items.get(fetch_id)
            if not item or item["status"] != "done":
                return None
        path = self.work / fetch_id / "audio.m4a"
        return path if path.is_file() else None

    def delete(self, fetch_id: str) -> bool:
        with self.lock:
            item = self.items.pop(fetch_id, None)
        if not item:
            return False
        item["cancel"].set()
        shutil.rmtree(self.work / fetch_id, ignore_errors=True)
        return True

    def sweep(self) -> None:
        now = self.clock()
        with self.lock:
            old = [k for k, i in self.items.items() if i["finished"] is not None and now - i["finished"] > KEEP]
        for fetch_id in old:
            self.delete(fetch_id)

    def blocked(self) -> float:
        """Seconds for which fetches are still refused at once (0: none)."""
        return max(0.0, self.blocked_until - self.clock())

    def _worker(self) -> None:
        while True:
            try:
                fetch_id = self.queue.get(timeout=300)
            except queue.Empty:
                self.sweep()
                continue
            self.process(fetch_id)

    def _set(self, item: dict[str, Any], **values: Any) -> None:
        with self.lock:
            item.update(values)

    def _fail(self, item: dict[str, Any], code: str) -> None:
        self._set(item, status="error", code=code, message=runner.MESSAGES[code], finished=self.clock())

    def process(self, fetch_id: str) -> None:
        with self.lock:
            item = self.items.get(fetch_id)
        if not item:
            return
        if self.blocked():
            self._fail(item, "refusing")
            return
        if self.blocked_until:  # the pause is over: count afresh
            self.blocked_until, self.refusals, self.refused_ids = 0.0, 0, set()
        folder = self.work / fetch_id
        cancel: threading.Event = item["cancel"]
        try:
            folder.mkdir(parents=True, exist_ok=True)
            self.sleep(cancel, max(0.0, self.last_end + GAP - self.clock()))
            with self.run_lock:
                code = self._attempts(item, folder, cancel)
        except Exception as exc:  # its words may hold an address: only the kind is logged
            print(f"[warn] Fetch failed: {type(exc).__name__}", flush=True)
            code = "failed"
        finally:
            self.last_end = self.clock()
        if cancel.is_set():
            shutil.rmtree(folder, ignore_errors=True)
            return
        if code == "refused":
            self.refused_ids.add(item["videoId"])
            if len(self.refused_ids) >= BREAKER_VIDEOS:
                self.blocked_until = self.clock() + BREAKER_SECONDS
        else:
            self.refused_ids = set()
        if code:
            shutil.rmtree(folder, ignore_errors=True)
            self._fail(item, code)
        else:
            self._set(item, status="done", percent=100, size=(folder / "audio.m4a").stat().st_size, finished=self.clock())

    def _attempts(self, item: dict[str, Any], folder: Path, cancel: threading.Event) -> str | None:
        """None when the file is there, else the code of what went wrong."""
        url = links.video(item["videoId"]).url
        sponsorblock = True
        tries = 0
        while not cancel.is_set():
            tries += 1
            self._set(item, status="running", tries=tries, percent=0)
            for old in folder.iterdir():
                old.unlink(missing_ok=True)

            def progress(line: str) -> None:
                if line.startswith("PCT "):
                    try:
                        self._set(item, percent=min(99, int(float(line[4:].strip().rstrip("%")))))
                    except ValueError:
                        pass

            status, out, err = self.run(self.binary(), arguments(folder, sponsorblock), url, LIMIT, cancel, progress, str(folder))
            if cancel.is_set():
                break
            info = self._info(folder)
            self._set(item, title=str(info.get("title") or "")[:300], author=str(info.get("channel") or info.get("uploader") or "")[:200])
            audio = folder / "audio.m4a"
            if status == 0 and audio.is_file() and 0 < audio.stat().st_size <= MAX_BYTES:
                return None
            if status == 0:  # nothing was refused, so there is nothing to try again
                if info.get("live_status") in ("is_live", "is_upcoming"):
                    return "live"
                too_big = audio.is_file() or "max-filesize" in out
                return "too_long" if too_big or (info.get("duration") or 0) > MAX_SECONDS else "failed"
            if status < 0:
                return "failed"  # over the time limit
            if sponsorblock and "sponsorblock" in err.lower():
                sponsorblock, tries = False, tries - 1
                continue
            reason = runner.classify(err)
            if tries >= runner.RETRIED.get(reason, 0):
                return reason
            self._set(item, status="waiting")
            self.sleep(cancel, runner.wait_after(tries))
        return "failed"

    @staticmethod
    def _info(folder: Path) -> dict[str, Any]:
        try:
            return json.loads((folder / "info.json").read_text(encoding="utf-8").splitlines()[-1])
        except (OSError, ValueError, IndexError):
            return {}
