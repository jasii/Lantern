"""A JSON answer that is gzipped when the client takes it, for the few routes with a large body. It carries an ETag,
so a client that already has the same body gets a 304.

Per route on purpose: a gzip middleware would also wrap audio ranges and event streams.
"""
from __future__ import annotations

import gzip
import hashlib
import json
from typing import Any

from fastapi import Request, Response

LEVEL = 5  # most of the saving of the highest level, at a fraction of its time


def accepts_gzip(header: str) -> bool:
    """Whether an Accept-Encoding header allows gzip: named, or covered by `*`, with a weight above zero."""
    weights: dict[str, float] = {}
    for part in header.lower().split(","):
        coding, *params = (p.strip() for p in part.split(";"))
        weight = 1.0
        for p in params:
            name, _, value = p.partition("=")
            if name.strip() == "q":
                try:
                    weight = float(value)
                except ValueError:
                    weight = 0.0
        weights[coding] = weight
    return weights.get("gzip", weights.get("*", 0.0)) > 0


def etag_matches(header: str, etag: str) -> bool:
    """Whether an If-None-Match header covers `etag`: a comma list or `*`, compared weakly."""
    opaque = etag.removeprefix("W/")
    return header.strip() == "*" or any(tag.strip().removeprefix("W/") == opaque for tag in header.split(","))


def compressed_json(request: Request, content: Any) -> Response:
    """`content` (plain JSON types only) as a ready response, so FastAPI does not walk it first."""
    body = json.dumps(content, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")
    # Weak: the same tag stands for the plain and the gzipped body.
    etag = f'W/"{hashlib.sha256(body).hexdigest()}"'
    headers = {"ETag": etag, "Vary": "Accept-Encoding", "Cache-Control": "private, no-cache"}
    if etag_matches(request.headers.get("if-none-match", ""), etag):
        return Response(status_code=304, headers=headers)
    if accepts_gzip(request.headers.get("accept-encoding", "")):
        body = gzip.compress(body, compresslevel=LEVEL)
        headers["Content-Encoding"] = "gzip"
    return Response(body, media_type="application/json", headers=headers)
