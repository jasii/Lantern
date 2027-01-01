"""AI provider settings and one small JSON chat client."""

from __future__ import annotations

import base64
import hashlib
import http.client
import json
import re
import time
import urllib.error
import urllib.request
from typing import Any

from cryptography.fernet import Fernet, InvalidToken

from .config import JWT_SECRET
from .db import get_db

PROVIDERS = ("anthropic", "openai", "gemini", "openrouter", "custom")
DEFAULT_MODELS = {
    "anthropic": "claude-haiku-5-5",
    "openai": "gpt-6-luna",
    "gemini": "gemini-3.5-flash-lite",
    "openrouter": "",
    "custom": "",
}
BASE_URLS = {
    "anthropic": "https://api.anthropic.com/v1",
    "openai": "https://api.openai.com/v1",
    "gemini": "https://generativelanguage.googleapis.com/v1beta",
    "openrouter": "https://openrouter.ai/api/v1",
}
DEFAULT_STYLE = (
    "Judge by title, author, description and category; when unsure, leave a book out.\n"
    "Use short, plain, kid-friendly collection names, in the books' language.\n"
    "Give a one-line reason per suggestion."
)
TIMEOUT = 60


class AIError(Exception):
    """`kind` is "timeout" or "network" when the provider never answered. ai_models.explain puts it in plain words."""

    def __init__(self, message: str, kind: str = "") -> None:
        super().__init__(message)
        self.kind = kind


def _fernet() -> Fernet:
    return Fernet(base64.urlsafe_b64encode(hashlib.sha256(JWT_SECRET.encode()).digest()))


def encrypt_key(key: str) -> str:
    return _fernet().encrypt(key.encode()).decode()


def decrypt_key(token: str | None) -> str:
    if not token:
        return ""
    try:
        return _fernet().decrypt(token.encode()).decode()
    except InvalidToken:
        return ""


def load_settings() -> dict[str, Any]:
    with get_db() as db:
        row = db.execute("SELECT * FROM ai_settings WHERE id = 1").fetchone()
    s = dict(row) if row else {"provider": "anthropic", "model": "", "base_url": "", "api_key_enc": None, "enabled": 0, "style_rules": None, "problem": None}
    s["api_key"] = decrypt_key(s.pop("api_key_enc", None))
    if s.get("style_rules") is None:
        s["style_rules"] = DEFAULT_STYLE
    return s


def public_settings(s: dict[str, Any]) -> dict[str, Any]:
    key = s.get("api_key") or ""
    return {
        "provider": s["provider"],
        "model": s["model"] or "",
        "defaultModel": DEFAULT_MODELS.get(s["provider"], ""),
        "base_url": s.get("base_url") or "",
        "enabled": bool(s.get("enabled")),
        "style_rules": s.get("style_rules") or "",
        "has_key": bool(key),
        "key_last4": key[-4:] if key else "",
        "ready": is_ready(s),
        "problem": (s.get("problem") or "") if is_configured(s) else "",
    }


def save_settings(provider: str, model: str, base_url: str, enabled: bool, style_rules: str, api_key: str | None, clear_key: bool) -> None:
    with get_db() as db:
        row = db.execute("SELECT provider, base_url, api_key_enc FROM ai_settings WHERE id = 1").fetchone()
        enc = row["api_key_enc"] if row else None
        # A saved key only ever goes to the service it was entered for.
        if row and (row["provider"] != provider or (row["base_url"] or "") != base_url):
            enc = None
        if clear_key:
            enc = None
        elif api_key:
            enc = encrypt_key(api_key.strip())
        db.execute(
            """
            INSERT INTO ai_settings (id, provider, model, base_url, api_key_enc, enabled, style_rules, updated_at)
            VALUES (1, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET provider=excluded.provider, model=excluded.model, base_url=excluded.base_url,
                api_key_enc=excluded.api_key_enc, enabled=excluded.enabled, style_rules=excluded.style_rules, updated_at=excluded.updated_at,
                problem=NULL, image_problem=CASE WHEN image_key_enc IS NULL THEN NULL ELSE image_problem END
            """,
            (provider, model, base_url, enc, int(enabled), style_rules, time.time()),
        )


def is_ready(s: dict[str, Any]) -> bool:
    """Set up, and nothing known to be wrong with it (see ai_models)."""
    return is_configured(s) and not s.get("problem")


def is_configured(s: dict[str, Any]) -> bool:
    if s["provider"] == "custom":
        return bool(s.get("base_url") and model_for(s))
    return bool(s.get("api_key") and model_for(s))


def model_for(s: dict[str, Any]) -> str:
    return (s.get("model") or "").strip() or DEFAULT_MODELS.get(s["provider"], "")


def _base(s: dict[str, Any]) -> str:
    return (s.get("base_url") or "").rstrip("/") if s["provider"] == "custom" else BASE_URLS[s["provider"]]


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """Never resend the API key to wherever a redirect points."""

    def redirect_request(self, *args, **kwargs):
        return None


_OPENER = urllib.request.build_opener(_NoRedirect)


MAX_RESPONSE_BYTES = 30 * 1024 * 1024


def _request(
    url: str, headers: dict[str, str], body: dict[str, Any] | bytes | None = None, timeout: float = TIMEOUT,
    content_type: str = "application/json",
) -> dict[str, Any]:
    """`body` is sent as JSON; bytes go as they are, with `content_type`."""
    data = body if body is None or isinstance(body, bytes) else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, headers={"Content-Type": content_type, "User-Agent": "Lantern", **headers})

    def scrub(text: str) -> str:
        for value in headers.values():
            for secret in {value, value.removeprefix("Bearer ")}:
                if len(secret) >= 8:
                    text = text.replace(secret, "***")
        return text

    try:
        with _OPENER.open(req, timeout=timeout) as resp:
            raw = resp.read(MAX_RESPONSE_BYTES + 1)
            if len(raw) > MAX_RESPONSE_BYTES:
                raise AIError("The service sent too large a reply")
            return json.loads(raw.decode() or "{}")
    except urllib.error.HTTPError as exc:
        detail = exc.read(2000).decode(errors="replace")[:300]
        raise AIError(scrub(f"HTTP {exc.code}: {detail}")) from None
    except (json.JSONDecodeError, UnicodeDecodeError):
        raise AIError("The AI service sent an unreadable reply") from None
    except (OSError, http.client.HTTPException) as exc:  # URLError and TimeoutError are OSErrors
        late = isinstance(exc, TimeoutError) or isinstance(getattr(exc, "reason", None), TimeoutError)
        raise AIError(scrub(str(exc)), "timeout" if late else "network") from None


def _openai_headers(s: dict[str, Any]) -> dict[str, str]:
    return {"Authorization": f"Bearer {s['api_key']}"} if s.get("api_key") else {}


def auth_headers(s: dict[str, Any]) -> dict[str, str]:
    if s["provider"] == "anthropic":
        return {"x-api-key": s["api_key"], "anthropic-version": "2023-06-01"}
    if s["provider"] == "gemini":
        return {"x-goog-api-key": s["api_key"]}
    return _openai_headers(s)


def parse_json(text: str) -> dict[str, Any]:
    text = re.sub(r"^```(?:json)?\s*|\s*```$", "", (text or "").strip(), flags=re.I)
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        start, end = text.find("{"), text.rfind("}")
        if start >= 0 and end > start:
            try:
                return json.loads(text[start : end + 1])
            except json.JSONDecodeError:
                pass
    raise AIError("The model did not return valid JSON")


def chat_json(system: str, user: str, settings: dict[str, Any] | None = None) -> dict[str, Any]:
    s = settings or load_settings()
    provider, model = s["provider"], model_for(s)
    if provider == "anthropic":
        out = _request(
            f"{_base(s)}/messages",
            {"x-api-key": s["api_key"], "anthropic-version": "2023-06-01"},
            {"model": model, "max_tokens": 4096, "system": system, "messages": [{"role": "user", "content": user}]},
        )
        text = "".join(b.get("text", "") for b in out.get("content", []) if b.get("type") == "text")
    elif provider == "gemini":
        out = _request(
            f"{_base(s)}/models/{model}:generateContent",
            {"x-goog-api-key": s["api_key"]},
            {
                "systemInstruction": {"parts": [{"text": system}]},
                "contents": [{"role": "user", "parts": [{"text": user}]}],
                "generationConfig": {"responseMimeType": "application/json"},
            },
        )
        parts = ((out.get("candidates") or [{}])[0].get("content") or {}).get("parts") or []
        text = "".join(p.get("text", "") for p in parts)
    else:
        body: dict[str, Any] = {"model": model, "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}]}
        if provider == "openai":
            body["response_format"] = {"type": "json_object"}
        out = _request(f"{_base(s)}/chat/completions", _openai_headers(s), body)
        text = ((out.get("choices") or [{}])[0].get("message") or {}).get("content") or ""
    return parse_json(text)


def list_model_entries(s: dict[str, Any], timeout: float = TIMEOUT) -> list[tuple[str, dict[str, Any]]]:
    """(id, the provider's own entry) for every model the key can use."""
    provider = s["provider"]
    size = {"anthropic": "?limit=100", "gemini": "?pageSize=200"}.get(provider, "")
    out = _request(f"{_base(s)}/models{size}", auth_headers(s), timeout=timeout)
    if provider == "gemini":
        return [
            (m["name"].removeprefix("models/"), m)
            for m in out.get("models", [])
            if "generateContent" in m.get("supportedGenerationMethods", [])
        ]
    entries = [(m["id"], m) for m in out.get("data", []) if m.get("id")]
    return entries if provider == "anthropic" else sorted(entries, key=lambda e: e[0])
