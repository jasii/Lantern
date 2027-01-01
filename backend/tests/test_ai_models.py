"""What a model can do, checking it when it is saved, failures in plain words, and who may use the AI."""
import io
import json
import time
import urllib.error

import pytest

from backend import ai, ai_models, audio_names, recap
from backend.db import get_db
from backend.tests.test_abs_cards import A, ROOT, env  # noqa: F401  (env is a fixture)
from backend.tests.test_image_gen import KEY, FakeResp, client, picture_b64  # noqa: F401  (client is a fixture)

# Before conftest puts its stand-ins there for each test.
REAL_LOOK_UP, REAL_RECHECK = ai_models._look_up, ai_models.recheck_if_old
AI = "/api/admin/ai"


class Provider:
    """Answers by the end of the path; an int is an HTTP error with a body, an exception is raised."""

    def __init__(self, monkeypatch):
        self.answers, self.urls = {}, []
        monkeypatch.setattr(ai, "_OPENER", self)
        monkeypatch.setattr(ai_models, "_look_up", REAL_LOOK_UP)

    def open(self, req, timeout=None):
        self.urls.append(req.full_url)
        answer = next((a for path, a in self.answers.items() if req.full_url.split("?")[0].endswith(path)), {})
        if isinstance(answer, Exception):
            raise answer
        if isinstance(answer, tuple):
            raise urllib.error.HTTPError("u", answer[0], "no", {}, io.BytesIO(answer[1].encode()))
        return FakeResp(answer)


@pytest.fixture()
def provider(client, monkeypatch):
    return Provider(monkeypatch)


def save_text(client, provider="openai", model="", key=KEY, **extra):
    body = {"provider": provider, "model": model, "base_url": "", "enabled": False, "style_rules": "", "api_key": key, **extra}
    return client.put(f"{AI}/settings", json=body, headers=ROOT())


def save_pictures(client, provider="openai", model="", key=KEY):
    return client.put(f"{AI}/image-settings", json={"provider": provider, "model": model, "api_key": key}, headers=ROOT())


def status(client):
    return client.get(f"{AI}/status", headers=ROOT()).json()


@pytest.mark.parametrize(
    "provider,model,text,pictures,listens",
    [
        ("anthropic", "claude-haiku-5-5", True, False, False),
        ("openai", "gpt-6-luna", True, False, True),
        ("openai", "gpt-image-2.6-flare", False, True, False),
        ("openai", "gpt-transcribe", False, False, False),
        ("openai", "text-embedding-3-small", False, False, False),
        ("gemini", "gemini-3.5-flash-lite", True, False, True),
        ("gemini", "gemini-nano-banana-2.1", False, True, False),
        ("gemini", "gemini-3.1-flash-image", False, True, False),
        ("gemini", "imagen-4.0-generate-001", False, False, False),
        ("custom", "anything", None, None, None),
        ("openrouter", "some/model", None, None, None),
    ],
)
def test_abilities_by_name(provider, model, text, pictures, listens):
    assert ai_models.abilities(provider, model) == {"text": text, "pictures": pictures, "listens": listens}


def test_the_default_models_fit_their_job():
    from backend.image_gen import DEFAULT_IMAGE_MODELS

    for provider, model in ai.DEFAULT_MODELS.items():
        assert not model or ai_models.abilities(provider, model)["text"]
    for provider, model in DEFAULT_IMAGE_MODELS.items():
        assert ai_models.abilities(provider, model)["pictures"]


def test_openrouter_says_it_itself():
    raw = {"architecture": {"input_modalities": ["text", "audio"], "output_modalities": ["image"]}}
    assert ai_models.abilities("openrouter", "x/y", raw) == {"text": False, "pictures": True, "listens": False}


def test_a_model_of_the_wrong_kind_is_not_saved(client):
    r = save_pictures(client, model="gpt-6-luna")
    assert r.status_code == 400 and "can't make pictures" in r.json()["detail"] and "gpt-image-2.6-flare" in r.json()["detail"]
    assert client.get(f"{AI}/image-settings", headers=ROOT()).json()["provider"] == ""
    r = save_text(client, model="gpt-image-2.6-flare")
    assert r.status_code == 400 and "only makes pictures" in r.json()["detail"]
    assert client.get(f"{AI}/settings", headers=ROOT()).json()["has_key"] is False


def test_status_before_and_after_setup(client):
    assert {k: (v["ready"], v["problem"], v["setup"]) for k, v in status(client).items()} == {
        "text": (False, "", "text"), "pictures": (False, "", "pictures"), "naming": (False, "", "text"),
    }
    assert save_text(client, "anthropic").json()["ready"] is True
    now = status(client)
    assert now["text"]["ready"] and not now["pictures"]["ready"]
    assert not now["naming"]["ready"] and "OpenAI or Google Gemini" in now["naming"]["problem"]
    assert save_pictures(client).json()["ready"] is True
    assert all(v["ready"] for v in status(client).values())


def test_only_the_server_admin_sees_the_ai(client):
    for path in ("status", "settings", "image-settings", "models", "image-models"):
        assert client.get(f"{AI}/{path}", headers=A()).status_code == 403


def test_a_refused_key_turns_the_feature_off_until_it_is_replaced(client, provider):
    provider.answers = {"/models/gpt-image-2.6-flare": (401, json.dumps({"error": {"message": f"Incorrect API key provided: {KEY}"}}))}
    out = save_pictures(client).json()
    assert out["ready"] is False and "accept the API key" in out["problem"] and out["note"] == "" and KEY not in json.dumps(out)
    assert status(client)["pictures"] == {"ready": False, "problem": out["problem"], "setup": "pictures"}
    provider.answers = {}
    assert save_pictures(client).json()["ready"] is True
    assert status(client)["pictures"]["problem"] == ""


def test_a_model_the_key_does_not_have(client, provider):
    gone = (404, json.dumps({"error": {"message": "The model does not exist", "code": "model_not_found"}}))
    provider.answers = {"/models/gpt-6-nope": gone, "/chat/completions": gone}
    assert "doesn't offer gpt-6-nope" in save_text(client, model="gpt-6-nope").json()["problem"]
    # Not listed any more, but it still answers.
    provider.answers["/chat/completions"] = {"choices": [{"message": {"content": '{"ok": true}'}}]}
    assert save_text(client, model="gpt-6-nope").json()["ready"] is True


@pytest.mark.parametrize("failure", [urllib.error.URLError("no route"), TimeoutError("slow"), (500, "oops"), (403, "Missing scopes: api.model.read"), (401, "Missing scopes: api.model.read")])
def test_what_cannot_be_checked_is_only_a_note(client, provider, failure):
    provider.answers = {"/models/gpt-6-luna": failure}
    out = save_text(client).json()
    assert out["ready"] is True and out["problem"] == "" and "couldn't be checked" in out["note"]


def test_openrouter_is_checked_against_its_list(client, provider):
    entry = lambda i, makes: {"id": i, "architecture": {"input_modalities": ["text"], "output_modalities": makes}}  # noqa: E731
    provider.answers = {"/key": {"data": {}}, "/models": {"data": [entry("a/chat", ["text"]), entry("a/draw", ["image"])]}}
    assert save_text(client, "openrouter", "a/chat:nitro").json()["ready"] is True
    assert "only makes pictures" in save_text(client, "openrouter", "a/draw").json()["problem"]
    out = client.get(f"{AI}/models", headers=ROOT()).json()
    assert out["models"] == ["a/chat"] and out["details"][0]["listens"] is False


def test_a_new_key_clears_what_the_borrowed_key_did_to_the_pictures(client, provider):
    bad = (401, "Incorrect API key")
    provider.answers = {"/models/gpt-image-2.6-flare": bad}
    save_text(client)
    assert save_pictures(client, key=None).json()["problem"]
    provider.answers = {"/models/gpt-image-2.6-flare": TimeoutError("slow")}
    save_text(client, key="sk-new-key-9999")
    assert status(client)["pictures"]["ready"] is True


def test_the_test_button_runs_despite_a_problem_and_clears_it(client, provider):
    provider.answers = {"/models/gpt-6-luna": (401, "Incorrect API key")}
    assert save_text(client).json()["ready"] is False
    provider.answers = {"/chat/completions": {"choices": [{"message": {"content": '{"ok": true}'}}]}}
    assert client.post(f"{AI}/test", headers=ROOT()).json() == {"ok": True, "message": "Connected"}
    assert status(client)["text"]["ready"] is True


def test_the_picture_test_makes_one_picture_and_clears_a_problem(client, provider):
    assert client.post(f"{AI}/image-test", headers=ROOT()).status_code == 400  # nothing set up
    assert client.post(f"{AI}/image-test", headers=A()).status_code == 403
    provider.answers = {"/models/gpt-image-2.6-flare": (401, "Incorrect API key")}
    assert save_pictures(client).json()["ready"] is False
    provider.answers = {"/images/generations": (400, '{"error": {"message": "Billing hard limit reached: billing"}}')}
    out = client.post(f"{AI}/image-test", headers=ROOT()).json()
    assert out["ok"] is False and "no credit" in out["message"] and KEY not in out["message"]
    assert status(client)["pictures"]["ready"] is False
    provider.answers = {"/images/generations": {"data": [{"b64_json": picture_b64()}]}}
    provider.urls.clear()
    out = client.post(f"{AI}/image-test", headers=ROOT()).json()
    assert out == {"ok": True, "message": "It works. gpt-image-2.6-flare made a test picture."}
    assert len(provider.urls) == 1 and status(client)["pictures"]["ready"] is True


def test_the_model_lists_leave_out_what_does_not_fit(client, provider):
    provider.answers = {"/models": {"data": [{"id": i} for i in ("gpt-6-luna", "gpt-image-2.6-flare", "whisper-1")]}}
    save_text(client)
    save_pictures(client)
    assert client.get(f"{AI}/models", headers=ROOT()).json()["models"] == ["gpt-6-luna"]
    assert client.get(f"{AI}/image-models", headers=ROOT()).json()["models"] == ["gpt-image-2.6-flare"]


def test_the_saved_models_are_looked_at_again_after_a_day(client, provider):
    save_text(client)
    provider.answers = {"/models/gpt-6-luna": (401, "Incorrect API key")}
    REAL_RECHECK()
    assert not ai_models._check_lock.locked() and status(client)["text"]["ready"] is True
    with get_db() as db:
        db.execute("UPDATE ai_settings SET checked_at = ?", (time.time() - ai_models.RECHECK_SECONDS - 1,))
    REAL_RECHECK()
    end = time.time() + 5
    while status(client)["text"]["ready"] and time.time() < end:
        time.sleep(0.02)
    assert status(client)["text"]["ready"] is False
    with ai_models._check_lock:  # the thread is done with this test's database
        pass


@pytest.mark.parametrize(
    "text,need,said",
    [
        ("HTTP 401: bad", "text", "accept the API key"),
        ('HTTP 400: {"error": {"message": "API key not valid. Please pass a valid API key."}}', "text", "accept the API key"),
        ("HTTP 403: Your organization must be verified to use the model", "pictures", "organization verified"),
        ('HTTP 429: {"error": {"code": "insufficient_quota"}}', "text", "no credit or quota"),
        ("HTTP 402: pay", "text", "no credit or quota"),
        ("HTTP 429: slow down", "text", "reached its limit"),
        ("HTTP 404: nope", "text", "doesn't offer m-1"),
        ('HTTP 400: {"error": {"code": "moderation_blocked"}}', "pictures", "content rules"),
        ("HTTP 503: down", "text", "having trouble"),
        ("HTTP 403: no", "text", "doesn't let this key"),
        ("HTTP 400: Model does not support the requested response modalities: image", "pictures", "can't make pictures"),
        ("HTTP 400: audio is not supported", "listens", "can't listen"),
        ('HTTP 400: {"error": {"message": "temperature is too high."', "text", "(temperature is too high)"),
        ("HTTP 400: <html>proxy</html>", "text", "didn't accept the request. Try"),
    ],
)
def test_failures_in_plain_words(text, need, said):
    out = ai_models.explain(ai.AIError(text), "openai", "m-1", need)
    assert said in out and "HTTP" not in out and "{" not in out


def test_no_answer_and_keys_in_plain_words():
    assert "took too long" in ai_models.explain(ai.AIError("x", "timeout"), "gemini")
    assert "couldn't reach Google Gemini" in ai_models.explain(ai.AIError("x", "network"), "gemini")
    assert KEY not in ai_models.explain(ai.AIError(f"HTTP 400: weird {KEY}"), "openai", key=KEY)


def test_a_text_model_that_cannot_listen_gives_way_to_the_usual_one(client):
    ai.save_settings("gemini", "gemma-4-27b-it", "", False, "", KEY, False)
    assert audio_names._settings()["model"] == ""


def test_only_the_admins_own_household_gets_recap_lines_from_the_ai(client, monkeypatch):
    ai.save_settings("openai", "", "", True, "", KEY, False)
    asked = []
    monkeypatch.setattr(ai, "chat_json", lambda *a, **k: asked.append(1) or {})
    now = time.time()
    with get_db() as db:
        for uid, name, admin in (("r-adm", "Boss", 1), ("r-kid", "Kit", 0), ("r-par", "Other", 0)):
            db.execute("INSERT INTO users (id, username, password_hash, role, is_server_admin, created_at) VALUES (?, ?, 'x', 'kid', ?, ?)", (uid, name, admin, now))
        for hid, owner in (("r-h1", "r-adm"), ("r-h2", "r-par")):
            db.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, ?, ?)", (hid, hid, owner, now))
            db.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, 'owner', ?)", (hid, owner, now))
        db.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES ('r-h1', 'r-kid', 'kid', ?)", (now,))
        assert [recap.may_use_ai(db, u) for u in ("r-adm", "r-kid", "r-par", "nobody")] == [True, True, False, False]
    monkeypatch.setattr(recap, "template_lines", lambda s: {"intro": "Hi"})
    monkeypatch.setattr(recap, "stats_hash", lambda s: "h")
    monkeypatch.setattr(recap, "ai_payload", lambda s: {})
    assert recap.get_lines("r-par", {"year": 2026}) == ({"intro": "Hi"}, "template") and not asked
    recap.get_lines("r-kid", {"year": 2026})
    assert asked
