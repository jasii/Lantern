from __future__ import annotations

import asyncio
import time
import logging
import re
from contextlib import asynccontextmanager

from fastapi import FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles

from .cast import mask_cast_tokens
from .archives import build_library, cleanup_expired_audio_cache
from .config import ASSETS_DIR, DATA_DIR, FRONTEND_DIR, FRONTEND_DIST
from .ai_suggest import resume_pending
from .mcp_server import McpApp
from .db import init_db
from .parental import RestBlocked, rest_blocked_handler
from .routes_abs import router as abs_router
from .routes_abs_sources import router as abs_sources_router
from .routes_abs_cards import router as abs_cards_router
from .routes_abs_export import router as abs_export_router
from .routes_card_details import router as card_details_router
from .routes_edited_archive import router as edited_archive_router
from .routes_abs_import import router as abs_import_router
from .routes_cards_create import router as cards_create_router
from .routes_card_icons import router as card_icons_router
from .routes_sources import router as sources_router
from .routes_podcasts import router as podcasts_router
from .routes_youtube import router as youtube_router
from .routes_original_cards import router as original_cards_router
from .routes_submissions import router as submissions_router
from . import original_cards, submissions
from .routes_print_sheet import router as print_sheet_router
from .cards_create import cleanup_drafts
from . import abs_audio_hashes, card_refresh, duplicate, edited_archive, loudness, store_ages
from .abs_cards import backfill_art_flags
from .abs_import import mark_interrupted
from .routes_analytics import router as analytics_router
from .routes_ai import router as ai_router
from .routes_art import router as art_router
from .routes_art_upload import router as art_upload_router
from .routes_settings import router as settings_router
from .routes_auth import router as auth_router
from .routes_family import household_router as family_household_router, router as family_router
from .routes_avatar_photos import router as avatar_photos_router
from .routes_children import me_router as me_layout_router, router as children_router
from .routes_households import router as households_router
from .routes_collections import router as collections_router
from .routes_icons import router as icons_router
from .routes_sharing import router as sharing_router
from .routes_library import router as library_router
from .routes_thumbnails import router as thumbnails_router
from . import thumbnails
from .routes_offline import router as offline_router
from .routes_library_stats import router as library_stats_router
from .routes_recap import router as recap_router
from .routes_cast import router as cast_router
from .routes_nfc import router as nfc_router
from .routes_streams import router as streams_router
from .body_limit import BodyLimitMiddleware
from .compressed_static import CompressedStaticFiles
from .security_headers import SecurityHeadersMiddleware
from .startup_checks import refuse_placeholder_password


class _HideTokens(logging.Filter):
    """Keep ?token= values, one-time upload links and cast links out of the access log."""

    def filter(self, record: logging.LogRecord) -> bool:
        if isinstance(record.args, tuple):
            record.args = tuple(
                mask_cast_tokens(re.sub(r"([?&]token=|/api/art-upload/)[^&?\s]+", r"\1***", a)) if isinstance(a, str) else a
                for a in record.args
            )
        return True


logging.getLogger("uvicorn.access").addFilter(_HideTokens())


async def _audio_cache_reaper():
    while True:
        await asyncio.sleep(60)
        try:
            cleanup_expired_audio_cache()
            if int(time.time()) % 3600 < 60:
                await asyncio.to_thread(cleanup_drafts)
                await asyncio.to_thread(submissions.cleanup)
        except Exception as exc:
            print(f"[warn] audio cache reaper error: {exc}")


mcp_app = McpApp()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    refuse_placeholder_password()
    init_db()
    mark_interrupted()
    cleanup_drafts()
    duplicate.cleanup_unfinished()
    original_cards.cleanup_work()
    card_refresh.clean_leftovers()
    edited_archive.cleanup_all()
    submissions.cleanup(startup=True)
    cards = build_library()
    print(f"[lantern] Indexed {len(cards)} card(s) from archives/")
    resume_pending()
    reaper_task = asyncio.create_task(_audio_cache_reaper())
    # Checks the art shape of Audiobookshelf cards made before the flag existed, off the startup path.
    art_task = asyncio.create_task(backfill_art_flags())
    # Pre-generates scaled-down thumbnails in DATA_DIR/metadata/thumbnails, off the startup path.
    thumb_task = asyncio.create_task(thumbnails.warmup_async())
    # Works out the audio checksums for the card page's manifest, one file at a time.
    hash_task = asyncio.create_task(abs_audio_hashes.run())
    # Measures how loud each book is (for the apps' even volume), one file at a time at low priority.
    loudness_task = asyncio.create_task(loudness.run())
    # Looks up missing age ranges for cards in the background, gently.
    store_ages_task = asyncio.create_task(store_ages.run())
    # Swaps new episodes into podcast cards that are set to update by themselves.
    podcast_task = asyncio.create_task(card_refresh.run_auto())
    try:
        async with mcp_app.lifespan():
            yield
    finally:
        reaper_task.cancel()
        art_task.cancel()
        thumb_task.cancel()
        abs_audio_hashes.stop()
        hash_task.cancel()
        loudness.stop()
        loudness_task.cancel()
        store_ages.stop()
        store_ages_task.cancel()
        podcast_task.cancel()


app = FastAPI(
    title="Lantern: Audiobookshelf-Compatible Library API",
    version="2.0.0",
    description="Multi-user .7z card library, on-demand audio streamer, Tracearr-style live monitor, and Audiobookshelf API.",
    lifespan=lifespan,
    # No public API docs: they list every route.
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)

# Innermost, so a too-large sign-in body is turned away before any route reads it.
app.add_middleware(BodyLimitMiddleware)


@app.middleware("http")
async def cache_site_files(request: Request, call_next):
    """Keep hashed bundles forever and check for a newer page on every load."""
    response = await call_next(request)
    path = request.url.path
    if path == "/":
        response.headers["Cache-Control"] = "no-cache"
    elif path.startswith("/static/") and response.status_code == 200:
        response.headers["Cache-Control"] = "public, max-age=31536000, immutable"
    return response


app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    # Other sites may call with their own token, never with this site's cookie.
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
)

app.add_middleware(SecurityHeadersMiddleware)

app.add_exception_handler(RestBlocked, rest_blocked_handler)

app.include_router(auth_router)
app.include_router(family_router)
app.include_router(family_household_router)
app.include_router(households_router)
app.include_router(children_router)
app.include_router(me_layout_router)
app.include_router(avatar_photos_router)
app.include_router(library_router)
app.include_router(thumbnails_router)
app.include_router(offline_router)
app.include_router(cast_router)
app.include_router(nfc_router)
app.include_router(library_stats_router)
app.include_router(streams_router)
app.include_router(analytics_router)
app.include_router(abs_router)
app.include_router(abs_sources_router)
app.include_router(abs_cards_router)
app.include_router(abs_export_router)
app.include_router(card_details_router)
app.include_router(edited_archive_router)
app.include_router(abs_import_router)
app.include_router(cards_create_router)
app.include_router(card_icons_router)
app.include_router(sources_router)
app.include_router(podcasts_router)
app.include_router(youtube_router)
app.include_router(original_cards_router)
app.include_router(submissions_router)
app.include_router(print_sheet_router)
app.include_router(collections_router)
app.include_router(icons_router)
app.include_router(sharing_router)
app.include_router(ai_router)
app.include_router(art_router)
app.include_router(art_upload_router)
app.include_router(settings_router)
app.include_router(recap_router)
# The MCP endpoint for AI assistants: /mcp (and /mcp/), bearer token required.
mcp_app.mount(app)

if ASSETS_DIR.exists():
    app.mount("/assets", StaticFiles(directory=str(ASSETS_DIR)), name="assets")


@app.get("/healthz")
def healthz():
    return {"ok": True}


@app.get("/")
def index_page():
    return FileResponse(str(FRONTEND_DIST / "index.html"))


@app.get("/sw.js")
def service_worker():
    # The worker is served from the site root so its scope covers the whole app. It is never cached, so a new
    # version is picked up on the next visit.
    path = FRONTEND_DIST / "sw.js"
    if not path.is_file():
        raise HTTPException(status_code=404, detail="Service worker not built")
    return FileResponse(
        str(path),
        media_type="text/javascript",
        headers={"Cache-Control": "no-cache", "Service-Worker-Allowed": "/"},
    )


@app.get("/invite/{token}")
def invite_page(token: str):
    # An invite link opens the web app on its own page; the app reads the token from the path.
    return FileResponse(str(FRONTEND_DIST / "index.html"))


# Vite's bundles; their names change with their content.
app.mount("/static", CompressedStaticFiles(directory=str(FRONTEND_DIST / "static"), check_dir=False), name="static")


@app.get("/app-debug.apk")
def download_android_apk():
    # The APK is not in git, so a server build serves it from the data volume.
    for path in (DATA_DIR / "app-debug.apk", FRONTEND_DIR / "app-debug.apk"):
        if path.is_file():
            return FileResponse(
                str(path),
                media_type="application/vnd.android.package-archive",
                filename="Lantern.apk",
            )
    raise HTTPException(status_code=404, detail="APK not uploaded")
