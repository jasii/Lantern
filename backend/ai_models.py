"""What an AI model can do, whether the saved one works, and provider failures in plain words.

Only OpenRouter's model list says what goes in and out of a model. For OpenAI, Gemini and Anthropic it is read from the
model's name, by the families in their docs. An ability is True, False, or None when there is no way to know (a custom
server): None never blocks anything.

The saved text and picture models are looked up when they are saved and about once a day after that, since providers
retire models. A definite problem (key refused, no such model, wrong kind of model) is kept in ai_settings and makes the
feature "not ready"; not reaching the provider is never a problem.
"""
from __future__ import annotations

import json
import re
import threading
import time
from typing import Any
from urllib.parse import quote

from . import ai
from .db import get_db

SERVICE_NAMES = {"anthropic": "Anthropic", "openai": "OpenAI", "gemini": "Google Gemini", "openrouter": "OpenRouter"}
CHECK_TIMEOUT = 10
RECHECK_SECONDS = 24 * 60 * 60
MODEL_ID = re.compile(r"[A-Za-z0-9._:/@~-]{1,120}")

_OPENAI_PICTURES = re.compile(r"^(gpt-image|chatgpt-image|dall-e)")
_OPENAI_NOT_CHAT = re.compile(
    r"image|dall-e|audio|realtime|live|transcribe|translate|whisper|tts|embedding|moderation|sora|babbage|davinci|instruct"
)
_GEMINI_PICTURES = re.compile(r"^gemini-.*(image|banana)")
_GEMINI_NOT_CHAT = re.compile(
    r"image|banana|tts|embedding|live|transcribe|translate|native-audio|computer-use|robotics|decision|omni|^(imagen|veo|lyria|aqa)"
)

_check_lock = threading.Lock()


def service_name(provider: str) -> str:
    return SERVICE_NAMES.get(provider, "The AI service")


# --- abilities --------------------------------------------------------------------------------------------------


def abilities(provider: str, model: str, raw: dict[str, Any] | None = None) -> dict[str, bool | None]:
    """{text, pictures, listens} for a model. `raw` is its entry in the provider's model list, when there is one."""
    shape = (raw or {}).get("architecture")
    if isinstance(shape, dict) and shape.get("output_modalities"):
        makes, takes = shape["output_modalities"], shape.get("input_modalities") or []
        return {"text": "text" in makes, "pictures": "image" in makes, "listens": "text" in makes and "audio" in takes}
    name = model.lower()
    if provider == "anthropic":
        return {"text": True, "pictures": False, "listens": False}
    if provider == "openai":
        text = not _OPENAI_NOT_CHAT.search(name)
        # A track is written down by OpenAI's own transcriber first, so any model that chats can name it.
        return {"text": text, "pictures": bool(_OPENAI_PICTURES.search(name)), "listens": text}
    if provider == "gemini":
        text = not _GEMINI_NOT_CHAT.search(name)
        return {"text": text, "pictures": bool(_GEMINI_PICTURES.search(name)), "listens": text and name.startswith("gemini")}
    return {"text": None, "pictures": None, "listens": None}


def wrong_kind(provider: str, model: str, need: str, raw: dict[str, Any] | None = None) -> str:
    """Why this model can't be used for `need` ("text" or "pictures"), or ""."""
    can = abilities(provider, model, raw)
    if can[need] is not False:
        return ""
    if need == "pictures":
        return f"{model} can't make pictures. Choose a picture model{_such_as(provider, need)}."
    if can["pictures"]:
        return f"{model} only makes pictures. Choose a text model here{_such_as(provider, need)}, and set pictures up under Pictures."
    return f"{model} can't answer in text. Choose a text model{_such_as(provider, need)}."


def _such_as(provider: str, need: str) -> str:
    from .image_gen import DEFAULT_IMAGE_MODELS

    default = (DEFAULT_IMAGE_MODELS if need == "pictures" else ai.DEFAULT_MODELS).get(provider)
    return f" such as {default}" if default else ""


def list_details(s: dict[str, Any]) -> list[dict[str, Any]]:
    """Every model the key can use: [{id, text, pictures, listens}]."""
    return [{"id": m, **abilities(s["provider"], m, raw)} for m, raw in ai.list_model_entries(s)]


# --- failures in plain words ------------------------------------------------------------------------------------


def _said(text: str) -> str:
    """The provider's own sentence from an error body, short, or ""."""
    body = text.partition(": ")[2]
    try:
        data = json.loads(body)
        error = data.get("error", data) if isinstance(data, dict) else ""
        body = error.get("message", "") if isinstance(error, dict) else str(error)
    except ValueError:  # cut off, or not JSON
        found = re.search(r'"message"\s*:\s*"((?:[^"\\]|\\.)*)', body)
        body = found.group(1) if found else ("" if body.lstrip().startswith(("{", "<")) else body)
    return " ".join(str(body).split())[:160].rstrip(" .")


def explain(exc: Exception, provider: str, model: str = "", need: str = "text", key: str = "") -> str:
    """A provider failure as one or two sentences for the admin. The raw text goes to the server log only."""
    text = str(exc)
    if key:
        text = text.replace(key, "***")
    name, model = service_name(provider), model or "that model"
    kind = getattr(exc, "kind", "")
    if kind == "timeout":
        return f"{name} took too long to answer. Try again in a few minutes."
    if kind == "network":
        return f"Lantern couldn't reach {name}. Check the server's internet connection{' and the base URL' if provider == 'custom' else ''}, then try again."
    found = re.match(r"HTTP (\d{3})\b", text)
    if not found:
        return text[:300]
    print(f"[warn] {name} failed: {text[:300]}")
    code, low, said = int(found.group(1)), text.lower(), _said(text)
    if _key_refused(code, low):
        return f"{name} didn't accept the API key. Check it in the AI settings."
    if "must be verified" in low:
        return f"{name} wants your organization verified before it lets you use {model}. Do that on their website, then try again."
    if code == 402 or any(w in low for w in ("insufficient_quota", "credit balance", "billing", "exceeded your current quota")):
        return f"{name} says the account has no credit or quota left. Check the billing on their website, then try again."
    if code == 429:
        return f"{name} is busy or has reached its limit. Try again in a few minutes."
    if _model_missing(code, low):
        return f"{name} doesn't offer {model} to this key. Choose another model in the AI settings."
    if any(w in low for w in ("moderation", "safety", "content_policy", "content policy", "prohibited")):
        return f"{name} refused this one because of its content rules. Try other words."
    if code >= 500:
        return f"{name} is having trouble right now. Try again in a few minutes."
    if code in (401, 403):
        return f"{name} doesn't let this key use {model}. Check what the key may do, or choose another model."
    if need == "pictures" and re.search(r"modalit|image generation|not support|unsupported|not a.*image", low):
        return f"{model} can't make pictures. Choose a picture model{_such_as(provider, need)} in the AI settings."
    if need == "listens" and re.search(r"modalit|audio|not support|unsupported", low):
        return f"{model} can't listen to audio. Choose another model in the AI settings."
    return f"{name} didn't accept the request{f' ({said})' if said else ''}. Try another model in the AI settings."


def _key_refused(code: int, low: str) -> bool:
    if "scope" in low:  # the key is good but may not do this
        return False
    return code == 401 or "api_key_invalid" in low or "api key not valid" in low or "invalid api key" in low or "incorrect api key" in low


def _model_missing(code: int, low: str) -> bool:
    return code == 404 or "model_not_found" in low or ("model" in low and ("does not exist" in low or "not a valid model" in low))


# --- checking the saved model -----------------------------------------------------------------------------------


def _look_up(s: dict[str, Any], model: str) -> dict[str, Any] | None:
    """The provider's entry for a model, or None when a list it is missing from doesn't settle it. Raises AIError."""
    provider, key = s["provider"], s.get("api_key") or ""
    if provider in ("anthropic", "openai", "gemini"):
        return ai._request(f"{ai.BASE_URLS[provider]}/models/{quote(model, safe='')}", ai.auth_headers(s), timeout=CHECK_TIMEOUT)
    if provider == "openrouter":
        # Its model list is public, so the key is asked about apart. A suffix such as ":nitro" is not in the list.
        ai._request(f"{ai.BASE_URLS[provider]}/key", {"Authorization": f"Bearer {key}"}, timeout=CHECK_TIMEOUT)
    entries = dict(ai.list_model_entries(s, timeout=CHECK_TIMEOUT))
    found = entries.get(model) or entries.get(model.partition(":")[0])
    if not found and provider == "openrouter" and not model.startswith(("openrouter/", "~", "@")):
        raise ai.AIError("HTTP 404: model_not_found")
    return found


def find_problem(s: dict[str, Any], model: str, need: str) -> tuple[str, str]:
    """(problem, note): what is certainly wrong with these settings, and what could not be checked. Both "" when all
    is well."""
    provider, key = s["provider"], s.get("api_key") or ""
    if not MODEL_ID.fullmatch(model):
        return "That model name is not valid.", ""
    wrong = wrong_kind(provider, model, need)
    if wrong:
        return wrong, ""
    try:
        return wrong_kind(provider, model, need, _look_up(s, model)), ""
    except ai.AIError as exc:
        text = str(exc)
        found = re.match(r"HTTP (\d{3})\b", text)
        code, low = int(found.group(1)) if found else 0, text.lower()
        if code and provider != "custom" and _key_refused(code, low):
            return explain(exc, provider, model, need, key), ""
        if code and provider != "custom" and _model_missing(code, low):
            # Some names still answer though they are no longer listed, so a text model gets one real question.
            if need == "text":
                try:
                    ai.chat_json('Reply with JSON only: {"ok": true}', "Say ok.", {**s, "model": model})
                    return "", ""
                except ai.AIError as again:
                    exc = again
                    if not _model_missing(code := _code(again), str(again).lower()) and not _key_refused(code, str(again).lower()):
                        return "", f"This couldn't be checked: {explain(again, provider, model, need, key)}"
            return explain(exc, provider, model, need, key), ""
        return "", f"This couldn't be checked: {explain(exc, provider, model, need, key)}"
    except Exception as exc:
        print(f"[warn] AI model check failed: {type(exc).__name__}")
        return "", "This couldn't be checked."


def _code(exc: Exception) -> int:
    found = re.match(r"HTTP (\d{3})\b", str(exc))
    return int(found.group(1)) if found else 0


def _keep(column: str, problem: str, saved_at: float | None) -> None:
    """Stored only while the settings are still the ones that were checked."""
    with get_db() as db:
        db.execute(f"UPDATE ai_settings SET {column} = ?, checked_at = ? WHERE id = 1 AND updated_at IS ?", (problem, time.time(), saved_at))


def check_text() -> str:
    """Looks the saved text model up and keeps the result. Returns a note when it could not be checked."""
    s = ai.load_settings()
    if not ai.is_configured(s):
        return ""
    problem, note = find_problem(s, ai.model_for(s), "text")
    if not note:
        _keep("problem", problem, s.get("updated_at"))
    return note


def check_pictures() -> str:
    from . import image_gen

    s = image_gen.load_image_settings()
    if not image_gen.is_configured(s):
        return ""
    problem, note = find_problem(s, image_gen.model_for(s), "pictures")
    if not note:
        _keep("image_problem", problem, s.get("updated_at"))
    return note


def text_works() -> None:
    """A real answer came back, whatever the look-up said."""
    s = ai.load_settings()
    _keep("problem", "", s.get("updated_at"))


def pictures_work() -> None:
    """A real picture came back, whatever the look-up said."""
    s = ai.load_settings()
    _keep("image_problem", "", s.get("updated_at"))


def recheck_if_old() -> None:
    """Checks both again in the background when the last look was over a day ago (or never)."""
    s = ai.load_settings()
    if not s.get("updated_at") or time.time() - (s.get("checked_at") or 0) < RECHECK_SECONDS:
        return

    def go() -> None:
        if not _check_lock.acquire(blocking=False):
            return
        try:
            # First, so that a provider that can't be reached isn't asked again on every page.
            with get_db() as db:
                db.execute("UPDATE ai_settings SET checked_at = ? WHERE id = 1", (time.time(),))
            check_text()
            check_pictures()
        except Exception as exc:
            print(f"[warn] AI check failed: {type(exc).__name__}")
        finally:
            _check_lock.release()

    threading.Thread(target=go, daemon=True).start()


# --- what is ready ----------------------------------------------------------------------------------------------


def status() -> dict[str, dict[str, Any]]:
    """For the server admin's pages: per feature {ready, problem, setup}. `setup` names the settings to open: "text" or
    "pictures". `problem` is "" when it simply isn't set up."""
    from . import audio_names, image_gen

    text, pictures = ai.load_settings(), image_gen.load_image_settings()
    text_problem = (text.get("problem") or "") if ai.is_configured(text) else ""
    naming, naming_problem = audio_names.ready(), ""
    if not naming and ai.is_configured(text):
        naming_problem = text_problem if text["provider"] in audio_names.LISTENERS else "Naming tracks from the audio needs OpenAI or Google Gemini."
    return {
        "text": {"ready": ai.is_ready(text), "problem": text_problem, "setup": "text"},
        "pictures": {
            "ready": image_gen.is_ready(pictures),
            "problem": (pictures.get("problem") or "") if image_gen.is_configured(pictures) else "",
            "setup": "pictures",
        },
        "naming": {"ready": naming, "problem": naming_problem, "setup": "text"},
    }
