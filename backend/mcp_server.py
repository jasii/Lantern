"""Lantern's MCP server: lets an AI assistant read the library and stats and fix card details, pictures and collections.

Served at /mcp (streamable HTTP, stateless, JSON replies). Sign in with `Authorization: Bearer <token>`: a `yt_` token
made in Admin > Devices, or a session token. Edit tools need the server admin; the stats tools follow the same
household rules as the admin pages. There are no tools that delete anything or touch users, households, tokens or
settings. Tools call the same functions the web routes use, and their activity-log entries say "MCP".
"""
import contextvars
import functools
import inspect
import io
import json
import re
from contextlib import asynccontextmanager
from typing import Any
from urllib.parse import urlsplit

from fastapi import HTTPException
from fastapi.concurrency import run_in_threadpool
from mcp.server.fastmcp import FastMCP
from mcp.server.fastmcp.exceptions import ToolError
from mcp.server.fastmcp.utilities.types import Image
from mcp.server.transport_security import TransportSecuritySettings
from PIL import Image as PILImage

from . import abs_cards, ai, ai_models, ai_suggest, card_overrides, icon_store, image_gen
from . import collection_store as store
from .archives import build_library, get_card_by_slug
from .artwork import UploadError
from .card_overrides import apply_track_titles
from .chapters import chapterize
from .config import APP_ORIGIN
from .auth import ADULT_ROLES, forwarded_https, lookup_user_by_token
from .db import get_db, log_activity
from .routes_art_upload import LIFETIME_SECONDS, make_upload_path
from .routes_analytics import admin_analytics, admin_digest, admin_history
from .routes_card_details import CardDetails, apply_card_edits, card_facets as _card_facets, reset_art_for, set_icon, set_titles
from .routes_collections import (
    create_collection_row,
    list_collections as _list_collections,
    reset_collection_art_for,
    update_collection_row,
)
from .routes_icons import list_icons as _list_icons
from .routes_library_stats import library_stats as _library_stats

CLIENT = "MCP"
MAX_BODY_BYTES = 1024 * 1024  # calls are plain text; pictures go through an upload link
SEE_IMAGE_MAX = 800  # longest side of a picture handed back to the agent

# How an agent should turn a square or wide picture (album art, a book cover) into tall card art before it calls
# set_card_art or set_collection_art. Without it the server fills the card with a blurred copy of the picture.
ART_RULE = (
    "Making card art from a square or wide picture (album art, a cover): make a tall picture in the card shape "
    "(638x1011, or bigger in that ratio) yourself before sending it. Keep the original picture near the top and extend "
    "its artwork downward with newly drawn scenery in the same style, so the bottom of the card is real artwork, not a "
    "blur, border or empty colour. Whenever you fix a picture, whatever its shape: the card should show only the title, "
    "the author and the artwork. Put the title at the top, centred, when that suits the artwork and is easy to do; "
    "otherwise leave it where it reads well in the upper part, never at the bottom. Keep the author's name if the "
    "picture has it. Remove badges and other extras: publisher and series logos, award seals, stickers, age or format "
    "labels, taglines; fill the space with matching artwork. Send the result full size."
)

_user_var: contextvars.ContextVar[dict[str, Any] | None] = contextvars.ContextVar("lantern_mcp_user", default=None)
_origin_var: contextvars.ContextVar[str] = contextvars.ContextVar("lantern_mcp_origin", default=APP_ORIGIN)


# --- who is calling ---------------------------------------------------------------------------------------------


def _who() -> dict[str, Any]:
    user = _user_var.get()
    if not user:
        raise ToolError("Not signed in")
    if user.get("locked"):
        raise ToolError("Parent lock is on")
    return user


def _admin() -> dict[str, Any]:
    user = _who()
    if not user.get("server_admin"):
        raise ToolError("This needs the server admin. Make the token while signed in as the admin.")
    return user


def _adult() -> dict[str, Any]:
    user = _who()
    if user.get("server_admin") or user.get("household_role") in ADULT_ROLES:
        return user
    raise ToolError("Parents only")


# --- helpers ----------------------------------------------------------------------------------------------------

TOOLS: list[Any] = []


def tool(fn):
    """Registers fn as a tool. Plain functions run in the threadpool; route errors become tool errors."""

    @functools.wraps(fn)
    async def run(*args, **kwargs):
        try:
            if inspect.iscoroutinefunction(fn):
                return await fn(*args, **kwargs)
            return await run_in_threadpool(fn, *args, **kwargs)
        except ToolError:
            raise
        except HTTPException as exc:
            raise ToolError(str(exc.detail)) from None
        except (image_gen.ImageGenError, UploadError, LookupError, ValueError) as exc:
            raise ToolError(str(exc)) from None

    TOOLS.append(run)
    return fn


def _meta(c: dict[str, Any]) -> dict[str, Any]:
    m = c.get("card") or {}
    return {
        "slug": c["slug"],
        "title": m.get("Title") or c["slug"],
        "author": m.get("Author") or "",
        "category": m.get("Category") or "",
        "language": m.get("Languages") or "",
        "source": c.get("source") or "archive",
        "coverUrl": c.get("coverUrl"),
        "tracks": len(c.get("tracks") or []),
    }


def _origin(scope, headers: dict[bytes, bytes]) -> str:
    """The server's address as the caller reached it, for the upload links handed back to them."""
    host = headers.get(b"host", b"").decode("latin-1")
    # The link goes into a shell command, so only plain host names and addresses are taken.
    if not re.fullmatch(r"[A-Za-z0-9.-]+(:\d+)?|\[[0-9A-Fa-f:.]+\](:\d+)?", host):
        return APP_ORIGIN.rstrip("/")
    if urlsplit(APP_ORIGIN).netloc.lower() == host.lower():
        return APP_ORIGIN.rstrip("/")
    client = scope.get("client")
    # Only a trusted proxy may say the caller used https.
    if forwarded_https(client[0] if client else None, headers.get(b"x-forwarded-proto", b"").decode("latin-1")):
        return f"https://{host}"
    return f"{scope.get('scheme', 'http')}://{host}"


def _upload_link(kind: str, key: str, admin: dict[str, Any]) -> dict[str, Any]:
    url = _origin_var.get() + make_upload_path(kind, key, admin, CLIENT)
    return {
        "status": "waiting for upload",
        "uploadUrl": url,
        "command": f"curl -sS --fail-with-body -X PUT -F 'file=@/path/to/picture.jpg' '{url}'",
        "next": "Run the command with the path of your picture file. The picture is saved only when it succeeds.",
        "expiresInSeconds": LIFETIME_SECONDS,
    }


def _cover_file(url: str | None):
    """The file behind a coverUrl (an upload override or the card's own cover), or None."""
    from .routes_library import cache_image

    if not url:
        return None
    if url.startswith("/api/card-art/"):
        return card_overrides.art_path(url.rsplit("/", 1)[1])
    if url.startswith("/api/collection-art/"):
        return store.art_path(url.rsplit("/", 1)[1])
    if url.startswith("/cache/"):
        return cache_image(url[len("/cache/") :])
    return None


def _look(path) -> Image:
    """A picture as MCP image content, shrunk to a sensible size for an agent to look at."""
    try:
        with PILImage.open(path) as img:
            img = img.convert("RGB")
            img.thumbnail((SEE_IMAGE_MAX, SEE_IMAGE_MAX))
            out = io.BytesIO()
            img.save(out, "JPEG", quality=85)
    except Exception:
        raise ToolError("Couldn't read that picture") from None
    return Image(data=out.getvalue(), format="jpeg")


def _text(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, default=str)


def _find_collection(key: str) -> dict[str, Any]:
    cards = build_library()
    with get_db() as db:
        col = store.find(db, cards, key)
    if not col:
        raise ToolError("Collection not found")
    return col


# --- library ----------------------------------------------------------------------------------------------------


@tool
def list_cards(
    query: str = "",
    category: str = "",
    source: str = "",
    missing_art: bool = False,
    wrong_shape_art: bool = False,
    limit: int = 100,
    offset: int = 0,
) -> dict[str, Any]:
    """Lists cards in the library: slug, title, author, category, language, source ("archive" or "audiobookshelf"),
    coverUrl and track count. `query` matches title, author or description; `category` is exact (see card_facets);
    `source` filters by where the card came from; `missing_art` keeps only cards with no picture;
    `wrong_shape_art` keeps only Audiobookshelf cards whose source picture is not card-shaped (square, wide or too short), so
    their art needs fixing: get_card_art, then set_card_art following the card art rule in the server instructions."""
    _admin()
    with get_db() as db:
        wrong = {r["slug"] for r in db.execute("SELECT slug FROM abs_cards WHERE art_needs_fix = 1")} if wrong_shape_art else set()
    q, cat, src = query.strip().casefold(), category.strip().casefold(), source.strip().casefold()
    found = []
    for c in build_library():
        m = c.get("card") or {}
        if cat and (m.get("Category") or "").strip().casefold() != cat:
            continue
        if src and (c.get("source") or "archive").casefold() != src:
            continue
        if missing_art and c.get("coverUrl"):
            continue
        if wrong_shape_art and c["slug"] not in wrong:
            continue
        if q and q not in " ".join(str(m.get(k) or "") for k in ("Title", "Author", "Description")).casefold() and q not in c["slug"].casefold():
            continue
        found.append(_meta(c))
    limit = max(1, min(int(limit), 500))
    offset = max(0, int(offset))
    return {"total": len(found), "offset": offset, "cards": found[offset : offset + limit]}


@tool
def get_card(slug: str) -> dict[str, Any]:
    """One card in full: details (title, author, description, category, language, age), tracks with their icons, and the picture URL.
    Tracks are numbered as the app shows them (one per chapter for a one-file book); a renamed track also shows its `originalTitle`."""
    _admin()
    c = get_card_by_slug(slug)
    if c is None:
        raise ToolError("Card not found")
    with get_db() as db:
        needs_fix = abs_cards.art_flag(db, slug)
    return {
        **_meta(c),
        # True when the source picture is not card-shaped (see list_cards wrong_shape_art); null when unknown or not checked.
        "artNeedsFix": needs_fix,
        "details": c.get("card") or {},
        "tracks": [
            {"num": t["num"], "title": t["title"], "duration": t.get("duration"), "iconUrl": t.get("iconUrl"),
             **({"originalTitle": t["originalTitle"]} if t.get("originalTitle") is not None else {})}
            for t in apply_track_titles(chapterize(c)).get("tracks") or []
        ],
        "hasCustomPicture": bool(c.get("coverUrl") and ("/api/card-art/" in c["coverUrl"])),
    }


@tool
def set_track_titles(slug: str, titles: dict[int, str]) -> dict[str, Any]:
    """Renames tracks of a card (uploaded or Audiobookshelf). `titles` maps the track number, as get_card shows it, to the new
    title (up to 200 characters); "" puts that track back to its own title. Other tracks keep their titles."""
    admin = _admin()
    card = set_titles(slug, {int(n): t for n, t in titles.items()}, admin, CLIENT)
    return {
        "slug": slug,
        "tracks": [
            {"num": t["num"], "title": t["title"], **({"originalTitle": t["originalTitle"]} if t.get("originalTitle") is not None else {})}
            for t in apply_track_titles(chapterize(card or {})).get("tracks") or []
        ],
    }


@tool
def card_facets() -> dict[str, Any]:
    """The categories and languages already used in the library, so edits can match them."""
    return _card_facets(_admin())


# --- details ----------------------------------------------------------------------------------------------------


@tool
def update_card_details(
    slug: str,
    title: str | None = None,
    author: str | None = None,
    category: str | None = None,
    language: str | None = None,
    description: str | None = None,
    age: str | None = None,
) -> dict[str, Any]:
    """Changes a card's details. Send only the fields to change; an empty string clears the edit on an uploaded card
    (an Audiobookshelf card needs a title)."""
    admin = _admin()
    body = CardDetails(title=title, author=author, category=category, language=language, description=description, age=age)
    changes = {k: v.strip() for k, v in body.model_dump(exclude_none=True).items()}
    if not changes:
        raise ToolError("Send at least one field to change")
    card = apply_card_edits(slug, changes, admin, CLIENT)
    return _meta(card) if card else {}


# --- card pictures ----------------------------------------------------------------------------------------------


@tool
def get_card_art(slug: str):
    """Returns the card's current picture as an image, so you can look at it."""
    _admin()
    c = get_card_by_slug(slug)
    if c is None:
        raise ToolError("Card not found")
    path = _cover_file(c.get("coverUrl"))
    if not path:
        raise ToolError("This card has no picture")
    return [_look(path), _text({"slug": slug, "coverUrl": c.get("coverUrl")})]


@tool
def set_card_art(slug: str) -> dict[str, Any]:
    """Starts changing the card's picture: returns a one-time upload link and the curl command that sends your picture
    file (PNG, JPEG or WebP, up to 10 MB) to it. Nothing changes until you run that command; no token is needed for it.
    Never send picture data or base64 in a tool call. The picture is cropped to the card shape (638x1011 or bigger),
    keeping its resolution: send the file full size, do not shrink or compress it. For a square or wide source picture,
    follow the card art rule in the server instructions: extend the artwork down to fill the card. For every picture:
    title at the top and centred if it suits the artwork, keep the author, and remove badges and logos."""
    admin = _admin()
    if get_card_by_slug(slug) is None:
        raise ToolError("Card not found")
    return {"slug": slug, **_upload_link("card", slug, admin)}


@tool
def generate_card_art(slug: str, extra: str = ""):
    """Makes a picture for the card with the server's AI image generator and returns it as an image plus a previewId.
    Nothing is saved until apply_generated_art. Needs an image provider set up in Admin > AI. `extra` adds words to the prompt."""
    admin = _admin()
    preview_id, path = image_gen.generate_preview("card", slug, (extra or "")[: image_gen.MAX_EXTRA])
    log_activity("art_generate", user_id=admin["id"], username=admin["username"], client_name=CLIENT, details={"kind": "card"})
    return [_look(path), _text({"previewId": preview_id})]


@tool
def apply_generated_art(slug: str, preview_id: str) -> dict[str, Any]:
    """Saves a picture from generate_card_art as the card's picture. Previews expire after about an hour."""
    admin = _admin()
    out = image_gen.apply_preview("card", slug, preview_id, admin, CLIENT)
    return {"slug": slug, "coverUrl": (out.get("card") or {}).get("coverUrl")}


@tool
async def reset_card_art(slug: str) -> dict[str, Any]:
    """Back to the automatic picture: fetched from Audiobookshelf again, or the archive's own cover."""
    admin = _admin()
    card = await reset_art_for(slug, admin, CLIENT)
    return {"slug": slug, "coverUrl": (card or {}).get("coverUrl")}


# --- collection pictures ----------------------------------------------------------------------------------------


@tool
def get_collection_art(key: str):
    """Returns the collection's picture (its own, or its first book's cover) as an image."""
    _admin()
    col = _find_collection(key)
    cards = build_library()
    url = store.art_url(col["art"])
    if not url:
        first = next((c for c in cards if col["slugs"] and c["slug"] == col["slugs"][0]), None)
        url = first.get("coverUrl") if first else None
    path = _cover_file(url)
    if not path:
        raise ToolError("This collection has no picture")
    return [_look(path), _text({"key": col["key"], "coverUrl": url, "customArt": bool(col["art"])})]


@tool
def set_collection_art(key: str) -> dict[str, Any]:
    """Starts changing the collection's picture: returns a one-time upload link and the curl command that sends your
    picture file (PNG, JPEG or WebP, up to 10 MB) to it. Nothing changes until you run that command; no token is needed
    for it. Never send picture data or base64 in a tool call. The picture is cropped to the card shape: send the file
    full size. For a square or wide source picture, follow the card art rule in the server instructions. For every picture: title at the
    top and centred if it suits the artwork, and remove badges and logos."""
    admin = _admin()
    _find_collection(key)
    return {"key": key, **_upload_link("collection", key, admin)}


@tool
def generate_collection_art(key: str, extra: str = ""):
    """Makes a picture for the collection with the AI image generator; returns it as an image plus a previewId.
    Nothing is saved until apply_generated_collection_art."""
    admin = _admin()
    preview_id, path = image_gen.generate_preview("collection", key, (extra or "")[: image_gen.MAX_EXTRA])
    log_activity("art_generate", user_id=admin["id"], username=admin["username"], client_name=CLIENT, details={"kind": "collection"})
    return [_look(path), _text({"previewId": preview_id})]


@tool
def apply_generated_collection_art(key: str, preview_id: str) -> dict[str, Any]:
    """Saves a picture from generate_collection_art as the collection's picture."""
    admin = _admin()
    return image_gen.apply_preview("collection", key, preview_id, admin, CLIENT)


@tool
def reset_collection_art(key: str) -> dict[str, Any]:
    """Back to the automatic collection picture (the first book's cover)."""
    return reset_collection_art_for(key, _admin(), CLIENT)


# --- icons ------------------------------------------------------------------------------------------------------


@tool
def list_icons(query: str = "", page: int = 1, page_size: int = 60) -> dict[str, Any]:
    """The library of small track icons from the uploaded cards. `query` matches the track titles an icon came from."""
    return _list_icons(q=query[:200], page=max(1, int(page)), page_size=max(1, min(int(page_size), 200)), _admin=_admin())


@tool
def set_track_icon(slug: str, track: int, icon_id: str) -> dict[str, Any]:
    """Gives a track of any card an icon, using an id from list_icons."""
    admin = _admin()
    if not icon_store.icon_path(icon_id):
        raise ToolError("Unknown icon")
    card = set_icon(slug, int(track), icon_id, admin, CLIENT)
    return {"slug": slug, "tracks": [{"num": t["num"], "iconUrl": t.get("iconUrl")} for t in (card or {}).get("tracks", [])]}


# --- collections ------------------------------------------------------------------------------------------------


@tool
def list_collections() -> dict[str, Any]:
    """Every collection: key, name, source, cards (slug and title) and whether it has its own picture."""
    out = _list_collections(_admin())["collections"]
    return {
        "collections": [
            {"key": c["key"], "name": c["name"], "source": c["source"], "hidden": c["hidden"], "customArt": c["customArt"], "cards": c["cards"]}
            for c in out
        ]
    }


@tool
def create_collection(name: str, cards: list[str]) -> dict[str, Any]:
    """Makes a collection (name up to 60 characters) from card slugs, in that order."""
    admin = _admin()
    out = create_collection_row(name, list(cards), admin, CLIENT)
    ai_suggest.start_fill(out["key"])
    return out


@tool
def update_collection(
    key: str,
    name: str | None = None,
    add: list[str] | None = None,
    remove: list[str] | None = None,
    order: list[str] | None = None,
) -> dict[str, Any]:
    """Renames a collection, adds or removes cards (by slug), and/or reorders it. `order` lists slugs to put first, in that
    order; the other cards follow in their current order. Cards are removed from the collection only, never deleted."""
    admin = _admin()
    col = _find_collection(key)
    slugs = list(col["slugs"])
    if add or remove or order:
        drop = set(remove or [])
        slugs = [s for s in slugs if s not in drop] + [s for s in (add or []) if s not in slugs and s not in drop]
        if order:
            first = [s for s in dict.fromkeys(order) if s in slugs]
            slugs = first + [s for s in slugs if s not in first]
    changed = slugs if (add or remove or order) else None
    if name is None and changed is None:
        raise ToolError("Send a name, add, remove or order")
    out = update_collection_row(key, name, changed, admin, CLIENT)
    return {**out, "cards": len(slugs)}


@tool
def suggest_collections() -> dict[str, Any]:
    """Asks the server's text AI to look over the whole library and suggest collections. Returns the pending suggestions
    (this only lists them; accepting one is done in the app). Needs an AI provider set up in Admin > AI."""
    admin = _admin()
    settings = ai.load_settings()
    if not ai.is_ready(settings):
        raise ToolError((settings.get("problem") if ai.is_configured(settings) else "") or "Choose a provider and add an API key first")
    try:
        added = ai_suggest.run_scan()
    except Exception as exc:
        log_activity("ai_error", user_id=admin["id"], username=admin["username"], client_name=CLIENT, details={"trigger": "manual", "error": str(exc)[:300]})
        raise ToolError(ai_models.explain(exc, settings["provider"], ai.model_for(settings), key=settings.get("api_key") or "")) from None
    return {"added": added, "suggestions": ai_suggest.list_suggestions("pending")}


# --- stats ------------------------------------------------------------------------------------------------------


@tool
def library_stats() -> dict[str, Any]:
    """Counts and highlights for the whole library (cards, hours, categories, languages, recently added...)."""
    return _library_stats(_admin())


@tool
def listening_analytics(days: int = 30) -> dict[str, Any]:
    """Listening over the last `days` days (0 = all time): totals, top cards, categories, clients, per-person numbers.
    A parent's token sees only their own household."""
    return admin_analytics(days=max(0, min(int(days), 3660)), user_id=None, scope=None, admin=_adult())


@tool
def weekly_digest() -> dict[str, Any]:
    """The last 7 days per kid: top cards, time, new favourites and usual listening hour."""
    return admin_digest(scope=None, admin=_adult())


@tool
def listening_history(limit: int = 20) -> dict[str, Any]:
    """The most recent plays (newest last on the page): who, what, when, on which device. Up to 100."""
    return admin_history(days=30, user_id=None, q="", page=1, page_size=max(1, min(int(limit), 100)), scope=None, admin=_adult())


# --- server -----------------------------------------------------------------------------------------------------


def build_server() -> FastMCP:
    server = FastMCP(
        "Lantern",
        instructions=(
            "Lantern is a children's audiobook library. Read it, check listening stats, and fix card details, pictures "
            "and collections. There are no delete tools. Slugs identify cards; collection keys come from list_collections. "
            + ART_RULE
            + " To find cards whose picture is not card-shaped, call list_cards(wrong_shape_art=true), look at each with "
            "get_card_art, then send a fixed picture with set_card_art, following the card art rule above. "
            "set_card_art and set_collection_art return a one-time link: upload the picture file to it with curl, "
            "never as base64."
        ),
        stateless_http=True,
        json_response=True,
        streamable_http_path="/mcp",
        max_request_body_size=MAX_BODY_BYTES,
        # Every call carries a bearer token and the server sits behind a proxy under its own host name.
        transport_security=TransportSecuritySettings(enable_dns_rebinding_protection=False),
    )
    for fn in TOOLS:
        server.add_tool(fn)
    return server


async def _reply(send, status: int, body: dict[str, Any], headers: dict[str, str] | None = None) -> None:
    raw = json.dumps(body).encode()
    head = [(b"content-type", b"application/json"), (b"content-length", str(len(raw)).encode())]
    head += [(k.lower().encode(), v.encode()) for k, v in (headers or {}).items()]
    await send({"type": "http.response.start", "status": status, "headers": head})
    await send({"type": "http.response.body", "body": raw})


class McpApp:
    """The MCP endpoint as an ASGI app, with the bearer-token check in front. `mount` it on a FastAPI app and run
    `lifespan` inside the app's own lifespan (the session manager can only be started once per instance)."""

    def __init__(self) -> None:
        self.server = build_server()
        self.server.streamable_http_app()  # makes the session manager
        self.manager = self.server.session_manager

    async def __call__(self, scope, receive, send) -> None:
        if scope["type"] != "http":
            return
        headers = dict(scope.get("headers") or [])
        auth = headers.get(b"authorization", b"").decode("latin-1")
        scheme, _, token = auth.partition(" ")
        try:
            user = (
                await run_in_threadpool(lookup_user_by_token, token.strip(), "/mcp")
                if scheme.lower() == "bearer" and token.strip()
                else None
            )
        except HTTPException as exc:
            # An expired token (401) or one that is only good for something else (403).
            await _reply(send, exc.status_code, {"detail": exc.detail})
            return
        if not user:
            await _reply(send, 401, {"detail": "Authentication required"}, {"WWW-Authenticate": 'Bearer realm="Lantern"'})
            return
        if user.get("locked"):
            await _reply(send, 403, {"detail": "Parent lock is on"})
            return
        if not user.get("server_admin") and user.get("household_role") not in ADULT_ROLES:
            await _reply(send, 403, {"detail": "Parents only"})
            return
        marker = _user_var.set(user)
        origin_marker = _origin_var.set(_origin(scope, headers))
        try:
            await self.manager.handle_request({**scope, "path": "/mcp"}, receive, send)
        finally:
            _origin_var.reset(origin_marker)
            _user_var.reset(marker)

    def mount(self, app) -> None:
        """Serves /mcp and /mcp/ (a redirect would drop the bearer header on some clients)."""
        app.add_route("/mcp", self, include_in_schema=False)
        app.mount("/mcp", self)

    @asynccontextmanager
    async def lifespan(self):
        async with self.manager.run():
            yield
