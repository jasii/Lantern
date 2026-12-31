"""The helper's API, for the main server only: it has no sign-in and must not be published.

GET  /health
POST /list {url}              -> {kind, id, title, author, description, thumbnailUrl, videos: [...], more}
POST /fetch {videoId}         -> 202 {fetchId}
GET  /fetch/{id}              -> {status: queued|running|waiting|done|error, percent, tries, title, author, size, code, message}
GET  /fetch/{id}/file         -> the m4a
DELETE /fetch/{id}            cancels and deletes
GET  /version                 -> {version, latest, checkedAt, updatedAt, autoUpdate, previous, busy, problem, blockedUntil}
POST /update, /rollback       -> 202 the same; 409 while busy
PUT  /auto-update {enabled}   -> the same
Errors are {code, message}.
"""
from __future__ import annotations

import json
import os
import re
import shutil
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import jobs
import links
import listing
import updates

MAX_BODY = 8 * 1024
_FETCH = re.compile(r"/fetch/([0-9a-f]{32})(/file)?")


class Helper:
    def __init__(self, data: Path, bundled: Path) -> None:
        run_lock = threading.Lock()
        self.versions = updates.Versions(data, bundled, run_lock)
        self.fetches = jobs.Fetches(data / "work", self.versions.binary, run_lock)

    def view(self) -> dict:
        blocked = self.fetches.blocked()
        return {**self.versions.view(), "blockedUntil": time.time() + blocked if blocked else None}


def handler(helper: Helper) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        timeout = 60

        def log_message(self, *_args) -> None:
            pass

        def send(self, status: int, body: dict | None = None) -> None:
            data = json.dumps(body).encode() if body is not None else b""
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def error(self, status: int, code: str, message: str) -> None:
            self.send(status, {"code": code, "message": message})

        def body(self) -> dict:
            length = int(self.headers.get("content-length") or 0)
            if not 0 < length <= MAX_BODY or not (self.headers.get("content-type") or "").startswith("application/json"):
                raise ValueError
            data = json.loads(self.rfile.read(length))
            if not isinstance(data, dict):
                raise ValueError
            return data

        def route(self, method: str) -> None:
            try:
                self.answer(method)
            except links.LinkError as exc:
                self.error(exc.status, "link", str(exc))
            except listing.ListError as exc:
                self.error(exc.status, exc.code, str(exc))
            except jobs.Busy:
                self.error(429, "failed", "Too many downloads are waiting.")
            except ValueError:
                self.error(400, "failed", "Bad request")
            except (BrokenPipeError, ConnectionError):
                pass
            except Exception as exc:
                print(f"[warn] {method} failed: {type(exc).__name__}", flush=True)
                self.error(500, "failed", "Something went wrong.")

        def answer(self, method: str) -> None:
            path = self.path
            found = _FETCH.fullmatch(path)
            if method == "GET" and path == "/health":
                self.send(200, {"ok": True})
            elif method == "GET" and path == "/version":
                self.send(200, helper.view())
            elif method == "POST" and path == "/list":
                link = links.parse(str(self.body().get("url") or ""))
                self.send(200, listing.listing(helper.versions.binary(), link))
            elif method == "POST" and path == "/fetch":
                self.send(202, {"fetchId": helper.fetches.add(str(self.body().get("videoId") or ""))})
            elif found and method == "GET" and found[2]:
                self.file(helper.fetches.file(found[1]))
            elif found and method == "GET" and (view := helper.fetches.view(found[1])):
                self.send(200, view)
            elif found and method == "DELETE" and not found[2] and helper.fetches.delete(found[1]):
                self.send(200, {"ok": True})
            elif method == "POST" and path in ("/update", "/rollback"):
                what = path[1:]
                if what == "rollback" and not helper.versions.state["previous"]:
                    self.error(409, "failed", "There is no earlier version.")
                elif not helper.versions.start(what):
                    self.error(409, "busy", "An update is already going.")
                else:
                    self.send(202, {**helper.view(), "busy": what})
            elif method == "PUT" and path == "/auto-update":
                enabled = self.body().get("enabled")
                if not isinstance(enabled, bool):
                    raise ValueError
                helper.versions.set_auto(enabled)
                self.send(200, helper.view())
            else:
                self.error(404, "failed", "Not found")

        def file(self, path: Path | None) -> None:
            if not path:
                self.error(404, "failed", "Not found")
                return
            with path.open("rb") as audio:
                self.send_response(200)
                self.send_header("Content-Type", "audio/mp4")
                self.send_header("Content-Length", str(path.stat().st_size))
                self.end_headers()
                shutil.copyfileobj(audio, self.wfile, 256 * 1024)

        def do_GET(self) -> None:
            self.route("GET")

        def do_POST(self) -> None:
            self.route("POST")

        def do_PUT(self) -> None:
            self.route("PUT")

        def do_DELETE(self) -> None:
            self.route("DELETE")

    return Handler


def main() -> None:
    helper = Helper(Path(os.environ.get("DATA_DIR", "/data")), Path(os.environ.get("BUNDLED", "/app/bundled/yt-dlp")))
    helper.fetches.start()
    threading.Thread(target=helper.versions.daily, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", int(os.environ.get("PORT", "8000"))), handler(helper)).serve_forever()


if __name__ == "__main__":
    main()
