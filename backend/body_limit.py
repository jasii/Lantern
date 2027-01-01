"""A request body size limit for the routes people reach before they are signed in.

Plain ASGI so the bytes are counted as they arrive: a client that sends no Content-Length, or lies
about it, still can't make the server read more than the limit. Uploads and every other route are left alone.
"""
from __future__ import annotations

import json

MAX_BODY_BYTES = 64 * 1024

# Sign-in, the family profile and PIN routes (all under /api/auth/), invite links, and Audiobookshelf sign-in.
LIMITED_EXACT = ("/login",)
LIMITED_PREFIXES = ("/api/auth/", "/api/invites/")


def is_limited(path: str) -> bool:
    return path in LIMITED_EXACT or path.startswith(LIMITED_PREFIXES)


class BodyTooLarge(Exception):
    pass


class BodyLimitMiddleware:
    def __init__(self, app, max_bytes: int = MAX_BODY_BYTES) -> None:
        self.app = app
        self.max_bytes = max_bytes

    async def __call__(self, scope, receive, send) -> None:
        if scope["type"] != "http" or not is_limited(scope.get("path", "")):
            await self.app(scope, receive, send)
            return

        declared = next((v for k, v in scope.get("headers") or [] if k == b"content-length"), None)
        try:
            too_big = declared is not None and int(declared) > self.max_bytes
        except ValueError:
            too_big = False
        if too_big:
            await self._reject(send)
            return

        seen = 0
        started = False

        async def counted_receive():
            nonlocal seen
            message = await receive()
            if message["type"] == "http.request":
                seen += len(message.get("body") or b"")
                if seen > self.max_bytes:
                    raise BodyTooLarge()
            return message

        async def watching_send(message) -> None:
            nonlocal started
            if message["type"] == "http.response.start":
                started = True
            await send(message)

        try:
            await self.app(scope, counted_receive, watching_send)
        except BodyTooLarge:
            if started:
                raise
            await self._reject(send)

    @staticmethod
    async def _reject(send) -> None:
        body = json.dumps({"detail": "Request body too large"}).encode()
        await send(
            {
                "type": "http.response.start",
                "status": 413,
                "headers": [(b"content-type", b"application/json"), (b"content-length", str(len(body)).encode()), (b"connection", b"close")],
            }
        )
        await send({"type": "http.response.body", "body": body})
