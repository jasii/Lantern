"""Make a card from uploaded audio.

For the server admin, or a parent of a family that may add cards (require_card_adder). A parent sees only their family's
drafts and jobs (404 otherwise), has 3 open drafts at most and 100 hours of audio a card. A family on 'ask' gets the job
result {itemId, title, status: "waiting", submissionId, cardId}: see submissions.py. JSON uses camelCase.

Flow: upload audio into a draft, review the tracks, optionally send a cover, then start the make job and follow it with the
same job routes the Audiobookshelf import uses.

POST /api/admin/cards/drafts                       multipart, field `files` (one or many audio files, or one .zip of audio)
  -> 201 {draftId, tracks: [Track], cover: {available, source, from, upload, embedded, ai}}
  Track = {id, name, duration (seconds), title (a guess from the file name, or the file's own title tag for one file),
           hasChapters (two or more chapters), chapters: [{title, start, end}] (seconds),
           splitMarks (the chapters were set by a person with PUT .../marks, not read from the file)}
  Every draft view also has podcast: true when its tracks came from a podcast import (routes_podcasts.py), and prefill: {title, author, description, language} | null, what the card's details should start as. A copy of a card (see
  duplicate below) has more: {category, age, duplicate: true, splitTracks: [trackId] (whose own split choice starts on),
  trackIcons: [{trackId, iconId, iconUrl}], pieceIcons: [{trackId, start, end, iconId, iconUrl}],
  order: [{trackId, start, end}] | null (as make's order; null is the natural one)}.
  cover.source is "upload" (sent by POST .../cover, or fetched by an import), "embedded" (found in an audio file) or null when
  not available. cover.from is the source an import fetched it from ("youtube", "podcast", "librivox", "archive", or "card" for the picture of a copied card), else null.
  cover.upload, cover.embedded and cover.ai say which pictures the draft has.
  Accepted: .mp3 .m4a .m4b .aac .ogg .opus .flac .wav, and .zip files holding those. Each file is checked with ffprobe.
  Errors: 415 not audio (the message names the file), 413 too large (2 GB per file, 4 GB and 300 files per draft),
  400 bad request, 503 ffmpeg is missing. Nothing is kept from a refused request.
  Copy-protected audio (.aax .aaxc .aa .m4p, or an encrypted stream) is 415 "<name> is copy-protected, so it can't be used.
  Use a copy without protection."
GET /api/admin/cards/drafts                        -> {drafts: [{draftId, createdAt, updatedAt, tracks (a count), seconds, title}]},
  newest first, to find an abandoned draft. title is prefill.title, else the first track's title ("" with no tracks). A parent gets their
  family's; the server admin gets only the drafts with no family. A draft a running job is using is left out.
POST /api/admin/cards/drafts/{draftId}/files       same body; adds tracks after the ones already there -> 200 same shape as above
GET /api/admin/cards/drafts/{draftId}              -> the same shape (to reload a draft)
DELETE /api/admin/cards/drafts/{draftId}           -> {ok: true}. Drafts untouched for 24 hours are deleted by the server.
GET /api/admin/cards/drafts/{draftId}/cover        the picture (image/jpeg or image/png): the uploaded cover, else the embedded
                                                   one; 404 when there is none
POST /api/admin/cards/drafts/{draftId}/cover       multipart, field `file` (PNG, JPEG or WebP, 10 MB at most; checked by its
                                                   bytes) -> {cover: {available: true, source: "upload", from: null}}. 422 when it is not a
                                                   usable picture, 413 when too large.
GET /api/admin/cards/drafts/{draftId}/tracks/{trackId}/audio
                                                   the uploaded file, with Range support; Cache-Control: private, no-store
POST /api/admin/cards/drafts/{draftId}/tracks/{trackId}/pauses
                                                   starts looking for pauses (nothing happens when it is running or done;
                                                   after an error it tries again) -> the same body as GET
GET  .../pauses  -> {state: "none" | "running" | "done" | "error", message, options: {low: [Mark], medium: [Mark],
                     high: [Mark]}}; Mark = {title, start, end} (seconds). The lists are empty until state is "done", and a
                     list is empty when that pause length gives fewer than two pieces. low = pauses of 3 s or more,
                     medium = 2 s, high = 1.2 s; a cut is the middle of the pause; pieces shorter than 30 s are joined to a
                     neighbour; 200 pieces at most. One search runs at a time.
PUT  /api/admin/cards/drafts/{draftId}/tracks/{trackId}/marks
                                                   JSON {marks: [{title, start}]} -> the draft view. 2..500 marks become the
                                                   track's chapters (sorted, each ends where the next starts, the first
                                                   starts at 0: "Intro" is added when the first is later than 1 s; a blank
                                                   title is "Part N"). 400 for a start outside the track or two within 1 s
                                                   (the message names it), 409 while the card is being made.
                                                   {marks: []} puts the file's own chapters back.
POST /api/admin/cards/drafts/{draftId}/plan        JSON {tracks: [MakeTrack, as in make], splitChapters,
                                                   autoIcons: bool = false, order (as in make)}
                                                   -> {tracks: [{trackId, title, start, end, guess, unnamed, icon}], total,
                                                   canName}: exactly what make would write, with make's 400s. guess is the
                                                   title without the piece's own (for a whole file, the title). unnamed: a
                                                   piece of a split file whose title says nothing (empty, only digits and
                                                   punctuation, or "Part 3", "Kapitel 4" and the like); false for a whole
                                                   file. icon: {id, url} | null, the library picture make would use with
                                                   autoIcons; null without it, with a chosen number or picture, or no
                                                   match. canName: .../name can be used (server admin, service set up).
POST /api/admin/cards/drafts/{draftId}/tracks/{trackId}/name
                                                   server admin only (403). JSON {start, end} (seconds, 0 <= start < end <=
                                                   duration + 0.5, else 400) -> {title}: a name from what is said at the
                                                   start of that part (the first 75 seconds at most are sent to the OpenAI
                                                   or Gemini service in the AI settings); "" when nothing usable is said.
                                                   400 not set up, 429 busy or hourly limit, 502 the service failed,
                                                   503 no ffmpeg.
POST /api/admin/cards/drafts/{draftId}/separate    server admin only (403), optional JSON {autoIcons: bool = false} (kept in each
                                                   new draft's prefill as autoIcons: true)
                                                   -> 201 {drafts: [draftId]}: a draft of 2..50 tracks
                                                   (400 otherwise) becomes one draft per track, each with its file's cover,
                                                   title and author; the old draft is deleted. All or nothing. 409 while the
                                                   card is being made or audio is still being added.
Track routes answer 404 for a track that is not in the draft.
GET  .../drafts/{draftId}/cover[?which=upload|embedded|ai]
                                                   the picture the draft shows, or the one named (404 when it has none).
POST .../drafts/{draftId}/cover/generate           server admin only (403). JSON {title, author, description, category,
                                                   language, extra} (strings, all optional) -> {previewId, url}: an AI
                                                   picture from these details, previewed like card art (routes_art.py), with
                                                   its errors (400, 429, 502). 400 "Give the card a title first".
POST .../drafts/{draftId}/cover/ai                 server admin only. JSON {previewId} -> {cover}: keeps that preview as the
                                                   draft's AI picture, beside the others. 404 when it is not this draft's.
POST /api/admin/cards/duplicate                    JSON {slug} -> 201 {jobId}: copies a card into a new draft (see
                                                   duplicate.py); the card is not changed. Any card the person may see
                                                   (404 otherwise). 409 when another card is being copied, or for a family
                                                   with 3 unfinished cards. The job has kind "duplicate", total = audio files
                                                   + 1 and one result {itemId (the slug), title, status: "created", draftId,
                                                   prefill} or {itemId, title, status: "error", message}.
POST /api/admin/cards/drafts/{draftId}/make        JSON, starts the background job -> 201 {jobId}
  {title (required), author, category, age (like "4-7"), language, description (200 characters each, description 5000),
   tracks: [{id, title, iconNum: 1..100 | null, iconId: 32 hex | null, split: bool | null,
             pieces: [{start, end, title, iconNum, iconId}] (500 at most, default [])}]
                                                   (in the order they play; leave a track out to leave it off the card;
                                                    a blank title keeps the guessed one; iconNum null = the number icon of the
                                                    track's position; split null or left out follows splitChapters, false
                                                    keeps this track whole, true splits it. A split track with splitMarks
                                                    becomes exactly its marks, with no 30 minute cutting. pieces says what
                                                    the tracks of a split file are: one applies to the planned track whose
                                                    start and end are both within 0.05 s, others are ignored; a blank title
                                                    keeps the default one. Ignored for a file that stays one track),
   order: [{trackId, start, end}] | null
                         (500 at most, default null: the order the tracks of the card play in, after splitting. An entry
                          means the planned track of that file whose start and end are both within 0.05 s; for a file that
                          stays whole trackId is enough. Entries that match nothing, and repeats, are skipped. A planned
                          track that no entry names goes right after the one before it in the unarranged order (at the
                          front when there is none). null or [] keeps the order of tracks, each file's pieces by time.
                          Numbers, pictures and file names follow the arranged order),
   autoIcons: bool       (default false: every track without a chosen icon gets a library picture that fits its final
                          title, from the cards this person can see now, whole tracks before split pieces; no match means the number. iconId is a chosen
                          picture (routes_card_icons.py): 400 with iconNum too, or when unknown; the track's own iconNum and
                          iconId only hold when it stays whole, a split file's tracks take theirs from pieces),
   splitChapters: bool   (a file with two or more chapters becomes one track per chapter, and any track longer than 30 minutes is
                          cut into equal parts "Title (1/3)"; a split file's tracks without an icon of their own or a match
                          get number icons by position),
   normalise: bool       (even out loudness),
   coverDraft: "upload" | "embedded" | "ai" | "generated" | "none" | null
                         (null = automatic: the uploaded cover, else the embedded one, else a generated typographic cover;
                          a chosen source that does not exist falls back to the automatic order; "none" = no cover),
   followPodcast: bool  (default false: remember the finished card so its episodes can be refreshed, see routes_podcasts.py.
                         422 "Only whole episodes can be refreshed later." unless every track is one whole podcast episode),
   autoUpdate: bool     (default false: with followPodcast, new episodes are also swapped in by themselves)}
  Errors: 404 draft not found, 400 unknown track id or nothing picked or more than 500 tracks would result, 409 another card
  is being made, 422 bad body.
  Audio is converted to small MP3 (96 kbit/s); without normalise, a whole podcast episode, or a whole track of a copied
  card, that is already an MP3 of 128 kbit/s or less is kept as it is. The card is written like an uploaded card (a .7z archive: card.txt, tracks.txt,
  playlist.json, manifest.json, audio_files/*.mp3, images/cover_image.jpg, images/N.png), shared with the households that get
  new cards automatically, and the draft is deleted when it succeeds (kept when it fails, so it can be tried again).

The job is the import's job: the same row, list and routes, with kind "create".
GET  /api/admin/abs-import/jobs                    lists both kinds; each job has `kind` ("import" | "create")
GET  /api/admin/abs-import/jobs/{jobId}            {id, kind, sourceId (""), status ("running" | "done" | "cancelled" |
                                                    "interrupted"), total, done, counts: {created, exists, error},
                                                    createdAt, updatedAt, finishedAt, results, items, batchCollection, households}
POST /api/admin/abs-import/jobs/{jobId}/cancel     stops it (the running ffmpeg is killed); the draft stays
  For a create job: total is the number of tracks plus one (it is set exactly when the job starts) and done counts converted
  tracks; results is [] until the end, then one result {itemId (the draftId), title, status: "created" | "error", slug, cardId,
  message (on error)}. Only one create job runs at a time; it does not block an Audiobookshelf import.
"""
from __future__ import annotations

import asyncio
import json
import math
import uuid
from typing import Any, Literal

from fastapi import APIRouter, Depends, HTTPException, Request, UploadFile
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse
from pydantic import BaseModel, ConfigDict, Field, field_validator

from . import abs_import, audio_names, audio_prep, cards_create, duplicate, icon_store, image_gen, parental, submissions
from .artwork import UploadError, read_form_upload
from .archives import get_card_by_slug
from .auth import require_admin, require_card_adder
from .db import get_db, log_activity
from .routes_card_icons import match_titles

router = APIRouter(tags=["cards-create"])


class Piece(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    start: float = Field(allow_inf_nan=False)
    end: float = Field(allow_inf_nan=False)
    title: str = Field(default="", max_length=cards_create.TRACK_TITLE_MAX)
    icon_num: int | None = Field(default=None, alias="iconNum", ge=1, le=100)
    icon_id: str | None = Field(default=None, alias="iconId", max_length=64)


class TrackRef(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    track_id: str = Field(alias="trackId", max_length=40)
    start: float = Field(allow_inf_nan=False)
    end: float = Field(allow_inf_nan=False)


class MakeTrack(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    id: str = Field(max_length=40)
    title: str = Field(default="", max_length=cards_create.TRACK_TITLE_MAX)
    icon_num: int | None = Field(default=None, alias="iconNum", ge=1, le=100)
    icon_id: str | None = Field(default=None, alias="iconId", max_length=64)
    split: bool | None = None
    pieces: list[Piece] = Field(default_factory=list, max_length=cards_create.MAX_CARD_TRACKS)


class PlanIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    tracks: list[MakeTrack] = Field(min_length=1, max_length=cards_create.MAX_DRAFT_FILES)
    split_chapters: bool = Field(default=False, alias="splitChapters")
    auto_icons: bool = Field(default=False, alias="autoIcons")
    order: list[TrackRef] | None = Field(default=None, max_length=cards_create.MAX_CARD_TRACKS)


class Mark(BaseModel):
    title: str = Field(default="", max_length=2000)
    start: float = Field(allow_inf_nan=False)


class MarksIn(BaseModel):
    marks: list[Mark] = Field(max_length=cards_create.MAX_MARKS)


class SeparateIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    auto_icons: bool = Field(default=False, alias="autoIcons")


class NameIn(BaseModel):
    start: float
    end: float


class MakeIn(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    title: str = Field(max_length=200)
    author: str = Field(default="", max_length=200)
    # As much as a card can hold, so a copy of any card can be made as it is.
    category: str = Field(default="", max_length=200)
    age: str = Field(default="", max_length=200)
    language: str = Field(default="", max_length=200)
    description: str = Field(default="", max_length=5000)
    tracks: list[MakeTrack] = Field(min_length=1, max_length=cards_create.MAX_DRAFT_FILES)
    split_chapters: bool = Field(default=False, alias="splitChapters")
    normalise: bool = False
    cover_draft: Literal["upload", "embedded", "ai", "generated", "none"] | None = Field(default=None, alias="coverDraft")
    follow_podcast: bool = Field(default=False, alias="followPodcast")
    auto_update: bool = Field(default=False, alias="autoUpdate")
    auto_icons: bool = Field(default=False, alias="autoIcons")
    order: list[TrackRef] | None = Field(default=None, max_length=cards_create.MAX_CARD_TRACKS)

    @field_validator("title", "author", "category", "age", "language", "description")
    @classmethod
    def _tidy(cls, value: str) -> str:
        return " ".join(value.split())

    @field_validator("title")
    @classmethod
    def _title(cls, value: str) -> str:
        if not value:
            raise ValueError("A card needs a title")
        return value


class CoverIdea(BaseModel):
    title: str = Field(default="", max_length=200)
    author: str = Field(default="", max_length=200)
    description: str = Field(default="", max_length=5000)
    category: str = Field(default="", max_length=200)
    language: str = Field(default="", max_length=200)
    extra: str = Field(default="", max_length=image_gen.MAX_EXTRA)


class CoverPick(BaseModel):
    model_config = ConfigDict(populate_by_name=True)

    preview_id: str = Field(alias="previewId", max_length=100)


class DuplicateIn(BaseModel):
    slug: str = Field(max_length=300)


def _log(event: str, user: dict[str, Any], **details: Any) -> None:
    log_activity(event, user_id=user["id"], username=user["username"], client_name="Web", details=details)


def _fail(exc: cards_create.DraftError) -> HTTPException:
    return HTTPException(status_code=exc.status, detail=str(exc))


async def _receive(draft_id: str, files: list[UploadFile]) -> list[tuple[str, Any]]:
    """Saves each upload to a temporary file in the draft folder, refusing a file over the limit."""
    folder = cards_create.draft_dir(draft_id)
    room = cards_create.MAX_DRAFT_BYTES - cards_create.draft_bytes(draft_id)
    received = []
    try:
        for upload in files:
            name = upload.filename or ""
            cards_create._check_name(name)
            tmp = folder / f"incoming-{uuid.uuid4().hex}.part"
            received.append((name, tmp))
            size = 0
            with tmp.open("wb") as out:
                while chunk := await upload.read(1024 * 1024):
                    size += len(chunk)
                    room -= len(chunk)
                    if size > cards_create.MAX_FILE_BYTES or room < 0:
                        raise cards_create.DraftError("That is too much audio (2 GB per file, 4 GB per card)", 413)
                    out.write(chunk)
    except BaseException:
        for _n, tmp in received:
            tmp.unlink(missing_ok=True)
        raise
    return received


async def _add(meta: dict[str, Any], files: list[UploadFile]) -> None:
    received = await _receive(meta["id"], files)
    await asyncio.to_thread(cards_create.ingest, meta, received)


async def _form_files(request: Request) -> list[UploadFile]:
    """The `files` of a multipart upload. Read only after the sign-in check, and never more than a draft may hold."""
    cap = cards_create.MAX_DRAFT_BYTES + cards_create.MAX_DRAFT_FILES * 4096
    too_much = cards_create.DraftError("That is too much audio (2 GB per file, 4 GB per card)", 413)
    declared = request.headers.get("content-length", "")
    if declared.isdigit() and int(declared) > cap:
        raise too_much
    seen = 0

    async def receive():
        nonlocal seen
        message = await request.receive()
        seen += len(message.get("body") or b"")
        if seen > cap:
            raise too_much
        return message

    try:
        form = await Request(request.scope, receive).form(max_files=cards_create.MAX_DRAFT_FILES, max_fields=10)
    except cards_create.DraftError:
        raise
    except Exception:
        raise cards_create.DraftError("That upload could not be read (at most 300 files at a time)", 400) from None
    files = [v for k, v in form.multi_items() if k == "files" and not isinstance(v, str)]
    if not files:
        raise cards_create.DraftError("Send at least one audio file", 422)
    return files


@router.post("/api/admin/cards/drafts", status_code=201)
async def create_draft(request: Request, user: dict[str, Any] = Depends(require_card_adder)):
    family = None if user.get("server_admin") else user["household_id"]
    try:
        meta = await asyncio.to_thread(cards_create.new_draft, family, user["id"], submissions.MAX_OPEN_DRAFTS)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    try:
        await _add(meta, await _form_files(request))
    except cards_create.DraftError as exc:
        cards_create.delete_draft(meta["id"])
        raise _fail(exc) from None
    except BaseException:
        cards_create.delete_draft(meta["id"])
        raise
    out = cards_create.draft_view(cards_create.load_draft(meta["id"]))
    _log("card_draft_create", user, draft=meta["id"], tracks=len(out["tracks"]))
    return out


@router.get("/api/admin/cards/drafts")
def list_drafts(user: dict[str, Any] = Depends(require_card_adder)):
    family = None if user.get("server_admin") else user["household_id"]
    with get_db() as db:
        rows = db.execute(
            "SELECT kind, items_json FROM abs_import_jobs WHERE kind IN ('create', 'duplicate') AND status = 'running'"
        ).fetchall()
    # A draft being made into a card, or still being filled from a card, is not one to open.
    busy = {json.loads(r["items_json"])[0]["draftId" if r["kind"] == "duplicate" else "itemId"] for r in rows}
    return {"drafts": cards_create.list_drafts(family, busy)}


def _draft(draft_id: str, user: dict[str, Any]) -> dict[str, Any]:
    """The draft, for the server admin; a parent gets only their family's (others look missing)."""
    try:
        meta = cards_create.load_draft(draft_id)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    if not user.get("server_admin") and meta.get("householdId") != user["household_id"]:
        raise HTTPException(status_code=404, detail="Draft not found")
    return meta


@router.post("/api/admin/cards/drafts/{draft_id}/files")
async def add_files(draft_id: str, request: Request, user: dict[str, Any] = Depends(require_card_adder)):
    meta = _draft(draft_id, user)
    try:
        await _add(meta, await _form_files(request))
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    return cards_create.draft_view(cards_create.load_draft(draft_id))


@router.get("/api/admin/cards/drafts/{draft_id}")
def get_draft(draft_id: str, user: dict[str, Any] = Depends(require_card_adder)):
    return cards_create.draft_view(_draft(draft_id, user))


@router.delete("/api/admin/cards/drafts/{draft_id}")
def delete_draft(draft_id: str, user: dict[str, Any] = Depends(require_card_adder)):
    _draft(draft_id, user)
    cards_create.delete_draft(draft_id)
    return {"ok": True}


@router.get("/api/admin/cards/drafts/{draft_id}/cover")
def get_cover(
    draft_id: str, which: Literal["upload", "embedded", "ai"] | None = None, user: dict[str, Any] = Depends(require_card_adder)
):
    found = cards_create.cover_file(_draft(draft_id, user), which)
    if not found:
        raise HTTPException(status_code=404, detail="No cover")
    path, kind = found
    return FileResponse(path, media_type=kind, headers={"Cache-Control": "no-store"})


@router.post("/api/admin/cards/drafts/{draft_id}/cover")
async def upload_cover(draft_id: str, request: Request, user: dict[str, Any] = Depends(require_card_adder)):
    _draft(draft_id, user)
    try:
        raw = await read_form_upload(request)
        meta = await asyncio.to_thread(cards_create.set_uploaded_cover, draft_id, raw)
    except UploadError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    return {"cover": cards_create.draft_view(meta)["cover"]}


@router.post("/api/admin/cards/drafts/{draft_id}/cover/generate")
async def generate_cover(draft_id: str, body: CoverIdea, admin: dict[str, Any] = Depends(require_admin)):
    _draft(draft_id, admin)
    if not body.title.strip():
        raise HTTPException(status_code=400, detail="Give the card a title first")
    meta = {
        # The picture has the title written on it; what a copy adds to it does not belong there.
        "Title": body.title.strip().removesuffix(" (copy)"), "Author": body.author, "Description": body.description, "Category": body.category,
        "Languages": body.language,
    }
    try:
        preview_id, _ = await run_in_threadpool(image_gen.generate_preview, "draft", draft_id, body.extra, meta)
    except image_gen.ImageGenError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    _log("art_generate", admin, kind="draft")
    return {"previewId": preview_id, "url": image_gen.preview_url(preview_id)}


@router.post("/api/admin/cards/drafts/{draft_id}/cover/ai")
def keep_ai_cover(draft_id: str, body: CoverPick, admin: dict[str, Any] = Depends(require_admin)):
    _draft(draft_id, admin)
    try:
        jpeg = image_gen.take_preview(body.preview_id, "draft", draft_id)
        meta = cards_create.set_ai_cover(draft_id, jpeg)
    except image_gen.ImageGenError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    image_gen.discard_preview(body.preview_id)
    return {"cover": cards_create.draft_view(meta)["cover"]}


@router.post("/api/admin/cards/duplicate", status_code=201)
async def duplicate_card(body: DuplicateIn, user: dict[str, Any] = Depends(require_card_adder)):
    card = get_card_by_slug(body.slug)
    if not user.get("server_admin"):
        try:
            parental.check_card(user, card)
        except HTTPException:
            card = None  # a card this family may not see looks missing
    if not card:
        raise HTTPException(status_code=404, detail="Card not found")
    if not audio_prep.available():
        raise HTTPException(status_code=503, detail="Audio tools (ffmpeg) are not installed on the server")
    family = None if user.get("server_admin") else user["household_id"]
    try:
        job_id = duplicate.create_job(card, user["id"], family, submissions.MAX_OPEN_DRAFTS)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    duplicate.start_job(job_id)
    log_activity("card_duplicate", user_id=user["id"], username=user["username"], card_slug=body.slug, client_name="Web",
                 details={"job": job_id})
    return {"jobId": job_id}


AUDIO_TYPES = {
    ".mp3": "audio/mpeg", ".m4a": "audio/mp4", ".m4b": "audio/mp4", ".aac": "audio/aac", ".ogg": "audio/ogg",
    ".opus": "audio/ogg", ".flac": "audio/flac", ".wav": "audio/wav",
}


@router.get("/api/admin/cards/drafts/{draft_id}/tracks/{track_id}/audio")
def get_track_audio(draft_id: str, track_id: str, user: dict[str, Any] = Depends(require_card_adder)):
    try:
        path = cards_create.track_file(_draft(draft_id, user), track_id)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    kind = AUDIO_TYPES.get(path.suffix.lower(), "application/octet-stream")
    return FileResponse(path, media_type=kind, headers={"Cache-Control": "private, no-store"})


@router.post("/api/admin/cards/drafts/{draft_id}/tracks/{track_id}/pauses")
def start_pauses(draft_id: str, track_id: str, user: dict[str, Any] = Depends(require_card_adder)):
    meta = _draft(draft_id, user)
    try:
        cards_create.start_pauses(meta, track_id)
        return cards_create.pauses_view(meta, track_id)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None


@router.get("/api/admin/cards/drafts/{draft_id}/tracks/{track_id}/pauses")
def get_pauses(draft_id: str, track_id: str, user: dict[str, Any] = Depends(require_card_adder)):
    try:
        return cards_create.pauses_view(_draft(draft_id, user), track_id)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None


@router.put("/api/admin/cards/drafts/{draft_id}/tracks/{track_id}/marks")
def put_marks(draft_id: str, track_id: str, body: MarksIn, user: dict[str, Any] = Depends(require_card_adder)):
    _draft(draft_id, user)
    try:
        meta = cards_create.set_marks(draft_id, track_id, [m.model_dump() for m in body.marks])
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    return cards_create.draft_view(meta)


def _auto_icons(user: dict[str, Any], tracks: list[dict[str, Any]]) -> list[str | None]:
    """The library picture for each planned track, by the final titles, split pieces included. The page and the card
    both get them from here. A track with a chosen number or picture keeps that instead."""
    chosen = {t["iconId"] for t in tracks if t["iconId"]}
    return match_titles(user, [t["title"] for t in tracks], [t["piece"] for t in tracks], chosen)


@router.post("/api/admin/cards/drafts/{draft_id}/plan")
def plan(draft_id: str, body: PlanIn, user: dict[str, Any] = Depends(require_card_adder)):
    meta = _draft(draft_id, user)
    family = None if user.get("server_admin") else user["household_id"]
    try:
        tracks = cards_create.planned_tracks(meta, body.model_dump(by_alias=True), family)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    icons = _auto_icons(user, tracks) if body.auto_icons else [None] * len(tracks)
    out = []
    for t, icon in zip(tracks, icons):
        if t["iconNum"] or t["iconId"]:
            icon = None
        out.append(
            {
                "trackId": t["trackId"], "title": t["title"], "start": t["start"], "end": t["end"], "guess": t["guess"],
                "unnamed": t["piece"] and cards_create.unnamed(t["title"]),
                "icon": {"id": icon, "url": icon_store.icon_url(icon)} if icon else None,
            }
        )
    return {"tracks": out, "total": len(out), "canName": bool(user.get("server_admin")) and audio_names.ready()}


@router.post("/api/admin/cards/drafts/{draft_id}/tracks/{track_id}/name")
def name_track(draft_id: str, track_id: str, body: NameIn, user: dict[str, Any] = Depends(require_card_adder)):
    meta = _draft(draft_id, user)
    if not user.get("server_admin"):
        raise HTTPException(status_code=403, detail="Only the server admin can do this")
    try:
        path = cards_create.track_file(meta, track_id)
        duration = cards_create.find_track(meta, track_id)["duration"]
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    if not (math.isfinite(body.start) and math.isfinite(body.end) and 0 <= body.start < body.end <= duration + 0.5):
        raise HTTPException(status_code=400, detail="That part is not inside the track")
    if not audio_prep.available():
        raise HTTPException(status_code=503, detail="Audio tools (ffmpeg) are not installed on the server")
    try:
        return {"title": audio_names.name_track(path, body.start, body.end)}
    except audio_names.NamingError as exc:
        raise HTTPException(status_code=exc.status, detail=str(exc)) from None
    except audio_prep.AudioPrepError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from None


@router.post("/api/admin/cards/drafts/{draft_id}/separate", status_code=201)
def separate(draft_id: str, body: SeparateIn | None = None, user: dict[str, Any] = Depends(require_card_adder)):
    _draft(draft_id, user)
    if not user.get("server_admin"):
        raise HTTPException(status_code=403, detail="Only the server admin can do this")
    try:
        ids = cards_create.separate(draft_id, bool(body and body.auto_icons))
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    _log("card_draft_separate", user, draft=draft_id, drafts=len(ids))
    return {"drafts": ids}


@router.post("/api/admin/cards/drafts/{draft_id}/make", status_code=201)
async def make(draft_id: str, body: MakeIn, user: dict[str, Any] = Depends(require_card_adder)):
    meta = _draft(draft_id, user)
    family = None if user.get("server_admin") else user["household_id"]
    if not audio_prep.available():
        raise HTTPException(status_code=503, detail="Audio tools (ffmpeg) are not installed on the server")
    request = body.model_dump(by_alias=True)
    try:
        tracks = cards_create.planned_tracks(meta, request, family)
        planned = len(tracks)
        if body.follow_podcast:
            cards_create.check_follow(meta, request)
    except cards_create.DraftError as exc:
        raise _fail(exc) from None
    if body.auto_icons:
        # Matched now, so it is what this person can see now.
        request["matchedIcons"] = await asyncio.to_thread(_auto_icons, user, tracks)
    # Under the drafts' lock until the job is saved, so the draft cannot be separated in between.
    with cards_create._lock, get_db() as db:
        _draft(draft_id, user)
        running = abs_import.running_job(db, "create")
        if running:
            detail = "A card is already being made. Wait for it to finish or cancel it."
            if family and running["household_id"] != family:
                detail = "The server is busy adding another card. Try again in a few minutes."
            raise HTTPException(status_code=409, detail=detail)
        if family:
            try:
                submissions.check_room(db, family)
            except submissions.SubmissionError as exc:
                raise HTTPException(status_code=exc.status, detail=str(exc)) from None
        job_id = cards_create.create_job(db, draft_id, request, user["id"], planned, family)
    cards_create.start_job(job_id)
    _log("card_create_start", user, job=job_id, draft=draft_id, tracks=planned)
    return {"jobId": job_id}
