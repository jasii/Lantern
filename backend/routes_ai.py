from __future__ import annotations

import ipaddress
from urllib.parse import urlparse

import concurrent.futures
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel

from . import ai, ai_details, ai_models, ai_suggest, image_gen
from .auth import require_admin
from .db import log_activity

router = APIRouter(prefix="/api/admin/ai", tags=["ai"])

SUGGEST_TIMEOUT = 90


class SettingsBody(BaseModel):
    provider: str
    model: str = ""
    base_url: str = ""
    enabled: bool = False
    style_rules: str | None = None
    api_key: str | None = None
    clear_key: bool = False


class ImageSettingsBody(BaseModel):
    provider: str = ""  # "" turns picture making off
    model: str = ""
    style: str | None = None
    api_key: str | None = None
    clear_key: bool = False


class SuggestBody(BaseModel):
    collection_key: str | None = None


class AcceptBody(BaseModel):
    slugs: list[str] | None = None
    name: str | None = None


def _ready_settings() -> dict[str, Any]:
    s = ai.load_settings()
    if not ai.is_ready(s):
        raise HTTPException(400, (s.get("problem") if ai.is_configured(s) else "") or "Choose a provider and add an API key first")
    return s


def _text_reply(note: str | None = None) -> dict[str, Any]:
    s = ai.load_settings()
    more = {} if note is None else {"note": note}
    return {**ai.public_settings(s), "abilities": ai_models.abilities(s["provider"], ai.model_for(s)), **more}


def _picture_reply(note: str | None = None) -> dict[str, Any]:
    s = image_gen.load_image_settings()
    more = {} if note is None else {"note": note}
    return {**image_gen.public_image_settings(s), "abilities": ai_models.abilities(s["provider"], image_gen.model_for(s)), **more}


def _words(exc: Exception, s: dict[str, Any], need: str = "text") -> str:
    """Why the AI failed, for the admin."""
    model = image_gen.model_for(s) if need == "pictures" else ai.model_for(s)
    return ai_models.explain(exc, s["provider"], model, need, s.get("api_key") or "")


def _safe_base_url(url: str) -> bool:
    """https anywhere; plain http only for local and home-network hosts (LM Studio, Ollama)."""
    parts = urlparse(url)
    if parts.scheme == "https" and parts.hostname:
        return True
    if parts.scheme != "http" or not parts.hostname:
        return False
    if parts.hostname == "localhost":
        return True
    try:
        ip = ipaddress.ip_address(parts.hostname)
    except ValueError:
        return False
    return ip.is_private or ip.is_loopback


@router.get("/settings")
def get_settings(admin: dict[str, Any] = Depends(require_admin)):
    return {**_text_reply(), "providers": list(ai.PROVIDERS), "defaultModels": ai.DEFAULT_MODELS}


@router.put("/settings")
def put_settings(body: SettingsBody, admin: dict[str, Any] = Depends(require_admin)):
    if body.provider not in ai.PROVIDERS:
        raise HTTPException(400, "Unknown provider")
    base_url = body.base_url.strip() if body.provider == "custom" else ""
    if base_url and not _safe_base_url(base_url):
        raise HTTPException(400, "Base URL must use https://, or http:// on this computer or your home network")
    model = body.model.strip()[:120]
    wrong = ai_models.wrong_kind(body.provider, model, "text") if model else ""
    if wrong:
        raise HTTPException(400, wrong)
    rules = body.style_rules if body.style_rules is not None else ai.load_settings()["style_rules"]
    try:
        ai.save_settings(body.provider, model, base_url, body.enabled, rules[:4000], body.api_key, body.clear_key)
    except ai.AIError as exc:
        raise HTTPException(400, str(exc))
    log_activity("ai_settings", user_id=admin["id"], username=admin["username"], client_name="Web", details={"provider": body.provider, "enabled": body.enabled})
    note = ai_models.check_text()
    if image_gen.load_image_settings()["borrowed_key"]:  # the pictures use this key too
        ai_models.check_pictures()
    return _text_reply(note)


@router.get("/status")
def get_status(admin: dict[str, Any] = Depends(require_admin)):
    """What the AI is set up for: {text, pictures, naming}, each {ready, problem, setup}."""
    ai_models.recheck_if_old()
    return ai_models.status()


@router.get("/image-settings")
def get_image_settings(admin: dict[str, Any] = Depends(require_admin)):
    return _picture_reply()


@router.put("/image-settings")
def put_image_settings(body: ImageSettingsBody, admin: dict[str, Any] = Depends(require_admin)):
    if body.provider and body.provider not in image_gen.IMAGE_PROVIDERS:
        raise HTTPException(400, "Unknown image provider")
    model = body.model.strip()[:120]
    if model and not image_gen._MODEL_NAME.fullmatch(model):
        raise HTTPException(400, "That model name is not valid")
    wrong = ai_models.wrong_kind(body.provider, model, "pictures") if model and body.provider else ""
    if wrong:
        raise HTTPException(400, wrong)
    style = body.style.strip()[: image_gen.MAX_STYLE] if body.style is not None else None
    image_gen.save_image_settings(body.provider, model, style, body.api_key, body.clear_key)
    log_activity("ai_image_settings", user_id=admin["id"], username=admin["username"], client_name="Web", details={"provider": body.provider})
    note = ai_models.check_pictures()
    return _picture_reply(note)


@router.get("/image-models")
def get_image_models(admin: dict[str, Any] = Depends(require_admin)):
    """The models of the picture service that can make pictures."""
    s = image_gen.load_image_settings()
    if not image_gen.is_configured(s):
        return {"models": [], "details": [], "error": "Choose a provider and add an API key first"}
    try:
        details = [m for m in ai_models.list_details(s) if m["pictures"]]
        return {"models": [m["id"] for m in details], "details": details}
    except Exception as exc:
        return {"models": [], "details": [], "error": _words(exc, s, "pictures")}


@router.get("/models")
def get_models(admin: dict[str, Any] = Depends(require_admin)):
    """The models that answer in text, with what else each can do in `details`."""
    s = ai.load_settings()
    if not ai.is_configured({**s, "model": s.get("model") or "any"}):
        return {"models": [], "details": [], "error": "Choose a provider and add an API key first"}
    try:
        details = [m for m in ai_models.list_details(s) if m["text"] is not False]
        return {"models": [m["id"] for m in details], "details": details}
    except Exception as exc:
        return {"models": [], "details": [], "error": _words(exc, s)}


@router.post("/test")
def test(admin: dict[str, Any] = Depends(require_admin)):
    s = ai.load_settings()
    if not ai.is_configured(s):
        raise HTTPException(400, "Choose a provider and add an API key first")
    try:
        out = ai.chat_json('Reply with JSON only: {"ok": true}', "Say ok.", s)
        if out.get("ok"):
            ai_models.text_works()
            return {"ok": True, "message": "Connected"}
        return {"ok": False, "message": f"{ai.model_for(s)} answered, but not in the way Lantern needs. Try another model."}
    except Exception as exc:
        return {"ok": False, "message": _words(exc, s)}


@router.post("/image-test")
def test_pictures(admin: dict[str, Any] = Depends(require_admin)):
    """Makes one real picture with the saved settings."""
    s = image_gen.load_image_settings()
    if not image_gen.is_configured(s):
        raise HTTPException(400, "Choose a provider and add an API key first")
    try:
        image_gen.make_test_picture(s)
    except image_gen.ImageGenError as exc:
        return {"ok": False, "message": str(exc)}
    ai_models.pictures_work()
    return {"ok": True, "message": f"It works. {image_gen.model_for(s)} made a test picture."}


@router.post("/suggest")
def suggest(body: SuggestBody, admin: dict[str, Any] = Depends(require_admin)):
    s = _ready_settings()
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=1)
    if body.collection_key:
        future = pool.submit(ai_suggest.run_fill, body.collection_key, "manual")
    else:
        future = pool.submit(ai_suggest.run_scan)
    pool.shutdown(wait=False)
    try:
        return {"ok": True, "added": future.result(timeout=SUGGEST_TIMEOUT)}
    except concurrent.futures.TimeoutError:
        return {"ok": True, "added": None, "message": "Still working; new suggestions will appear shortly."}
    except Exception as exc:
        log_activity("ai_error", details={"trigger": "manual", "error": str(exc)[:300]})
        raise HTTPException(502, _words(exc, s))


@router.post("/suggest-details")
def suggest_details(admin: dict[str, Any] = Depends(require_admin)):
    """Categories and languages for the cards that have none. Only suggests: PATCH /api/admin/cards/{slug} saves them."""
    s = _ready_settings()
    try:
        return ai_details.suggest()
    except Exception as exc:
        log_activity("ai_error", details={"trigger": "details", "error": str(exc)[:300]})
        raise HTTPException(502, _words(exc, s))


@router.get("/suggestions")
def suggestions(status: str = Query(default="pending"), admin: dict[str, Any] = Depends(require_admin)):
    return {"suggestions": ai_suggest.list_suggestions(status)}


def _decide(sid: int, accept: bool, body: AcceptBody | None, admin: dict[str, Any]):
    try:
        out = ai_suggest.decide(sid, accept, body.slugs if body else None, body.name if body else None)
    except LookupError as exc:
        raise HTTPException(404, str(exc))
    except ValueError as exc:
        raise HTTPException(400, str(exc))
    log_activity("ai_accept" if accept else "ai_reject", user_id=admin["id"], username=admin["username"], client_name="Web", details={"id": sid, **out})
    return out


@router.post("/suggestions/{sid}/accept")
def accept(sid: int, body: AcceptBody | None = None, admin: dict[str, Any] = Depends(require_admin)):
    return _decide(sid, True, body, admin)


@router.post("/suggestions/{sid}/reject")
def reject(sid: int, admin: dict[str, Any] = Depends(require_admin)):
    return _decide(sid, False, None, admin)
