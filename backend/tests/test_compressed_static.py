"""Gzip for the web bundle's text files.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests/test_compressed_static.py
"""
import gzip
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from backend.compressed_static import CompressedStaticFiles

SCRIPT = b"const word = 'story';\n" * 200


@pytest.fixture()
def client(tmp_path):
    site = tmp_path / "static"
    site.mkdir()
    (site / "app.js").write_bytes(SCRIPT)
    (site / "font.woff2").write_bytes(b"font" * 100)
    (tmp_path / "secret.txt").write_text("secret")
    (site / "link.txt").symlink_to(tmp_path / "secret.txt")
    app = FastAPI()
    app.mount("/static", CompressedStaticFiles(directory=str(site)))
    return TestClient(app)


def get(client, path="/static/app.js", method="GET", **headers):
    """The response and its body as sent, before the client undoes any compression."""
    with client.stream(method, path, headers={"Accept-Encoding": "gzip", **{k.replace("_", "-"): v for k, v in headers.items()}}) as r:
        return r, b"".join(r.iter_raw())


def test_gzip_and_plain(client):
    packed, sent = get(client)
    assert packed.headers["content-encoding"] == "gzip" and packed.headers["vary"] == "Accept-Encoding"
    assert "javascript" in packed.headers["content-type"] and int(packed.headers["content-length"]) == len(sent)
    assert gzip.decompress(sent) == SCRIPT and len(sent) < len(SCRIPT)
    plain, body = get(client, Accept_Encoding="identity")
    assert body == SCRIPT and "content-encoding" not in plain.headers and plain.headers["vary"] == "Accept-Encoding"
    assert plain.headers["etag"] != packed.headers["etag"]


def test_head_and_not_modified(client):
    packed, sent = get(client)
    head, nothing = get(client, method="HEAD")
    assert nothing == b"" and head.headers["content-length"] == str(len(sent)) and head.headers["etag"] == packed.headers["etag"]
    for encoding in ("gzip", "identity"):
        tag = get(client, Accept_Encoding=encoding)[0].headers["etag"]
        r, body = get(client, Accept_Encoding=encoding, If_None_Match=f"W/{tag}")
        assert r.status_code == 304 and body == b"" and r.headers["etag"] == tag and r.headers["vary"] == "Accept-Encoding"
    # A tag for one encoding does not stand for the other.
    assert get(client, Accept_Encoding="identity", If_None_Match=packed.headers["etag"])[0].status_code == 200


def test_ranges_and_other_types_are_not_compressed(client):
    part, body = get(client, Range="bytes=0-9")
    assert part.status_code == 206 and body == SCRIPT[:10] and "content-encoding" not in part.headers
    font, _ = get(client, "/static/font.woff2")
    assert "content-encoding" not in font.headers and "vary" not in font.headers


def test_a_changed_file_is_compressed_again(client, tmp_path):
    get(client)
    (tmp_path / "static" / "app.js").write_bytes(b"new")
    assert gzip.decompress(get(client)[1]) == b"new"


def test_nothing_outside_the_folder(client):
    for path in ("/static/link.txt", "/static/%2e%2e/secret.txt", "/static/..%2fsecret.txt"):
        assert get(client, path)[0].status_code == 404
