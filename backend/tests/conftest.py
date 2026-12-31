"""Shared by every test: saving AI settings looks the model up with its provider, which a test must never do."""
import pytest

from backend import ai_models


@pytest.fixture(autouse=True)
def no_ai_look_up(monkeypatch):
    monkeypatch.setattr(ai_models, "_look_up", lambda s, model: None)
    monkeypatch.setattr(ai_models, "recheck_if_old", lambda: None)
