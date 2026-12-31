"""StaticFiles that gzips the text files of the web bundle, for a server with no compressing proxy in front.

Each file is compressed once and kept in memory. Finding the file (with its path and link checks) stays StaticFiles' own.
"""
from __future__ import annotations

import gzip
from functools import lru_cache
from pathlib import Path

import anyio
from fastapi.staticfiles import StaticFiles
from starlette.datastructures import Headers
from starlette.responses import FileResponse, Response
from starlette.staticfiles import NotModifiedResponse
from starlette.types import Scope

from .compressed_json import accepts_gzip

TEXT_SUFFIXES = frozenset({".js", ".css", ".svg", ".json", ".html", ".map", ".txt"})
CONDITIONAL = (b"if-none-match", b"if-modified-since")


@lru_cache(maxsize=64)
def _gzipped(path: str, mtime_ns: int, size: int) -> bytes:
    return gzip.compress(Path(path).read_bytes(), compresslevel=9)


class CompressedStaticFiles(StaticFiles):
    async def get_response(self, path: str, scope: Scope) -> Response:
        # Without the conditional headers: which ETag they must match depends on the encoding, decided here.
        bare = {**scope, "headers": [h for h in scope["headers"] if h[0] not in CONDITIONAL]}
        response = await super().get_response(path, bare)
        if not isinstance(response, FileResponse) or response.status_code != 200:
            return response
        request = Headers(scope=scope)
        if Path(response.path).suffix.lower() in TEXT_SUFFIXES:
            response.headers["Vary"] = "Accept-Encoding"
            if "range" not in request and accepts_gzip(request.get("accept-encoding", "")):
                response = await self._compressed(response, scope["method"])
        if self.is_not_modified(response.headers, request):
            return NotModifiedResponse(response.headers)
        return response

    async def _compressed(self, plain: FileResponse, method: str) -> Response:
        found = plain.stat_result
        body = await anyio.to_thread.run_sync(_gzipped, str(plain.path), found.st_mtime_ns, found.st_size)
        headers = {k: v for k, v in plain.headers.items() if k not in ("content-length", "accept-ranges")}
        headers["content-encoding"] = "gzip"
        headers["content-length"] = str(len(body))
        headers["etag"] = plain.headers["etag"].rstrip('"') + '-gzip"'
        return Response(b"" if method == "HEAD" else body, headers=headers)
