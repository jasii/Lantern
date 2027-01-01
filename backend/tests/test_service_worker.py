"""The service worker is served from the site root so its scope covers the whole app.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

from fastapi.testclient import TestClient

from backend import main


def test_sw_is_served_at_root_with_scope_header(tmp_path, monkeypatch):
    (tmp_path / "sw.js").write_text("// worker")
    monkeypatch.setattr(main, "FRONTEND_DIST", tmp_path)
    client = TestClient(main.app)
    res = client.get("/sw.js")
    assert res.status_code == 200
    assert res.headers["content-type"].startswith("text/javascript")
    assert res.headers["service-worker-allowed"] == "/"
    assert res.headers["cache-control"] == "no-cache"
    assert res.text == "// worker"


def test_sw_missing_is_404(tmp_path, monkeypatch):
    monkeypatch.setattr(main, "FRONTEND_DIST", tmp_path)
    assert TestClient(main.app).get("/sw.js").status_code == 404
