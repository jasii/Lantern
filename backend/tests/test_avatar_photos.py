"""Photo avatars: upload rules, access, avatarUrl in payloads, cleanup.

Run with: uv run --with pytest --with httpx --with-requirements backend/requirements.txt pytest backend/tests
"""
import os

os.environ.setdefault("JWT_SECRET", "x" * 48)

import io

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from PIL import Image

from backend import auth, avatar_photos, db, ratelimit
from backend import routes_auth, routes_avatar_photos, routes_children, routes_family, routes_households, routes_streams
from backend.db import get_db, hash_secret


def add_user(conn, uid, name, role="parent", server_admin=False):
    conn.execute(
        "INSERT INTO users (id, username, password_hash, role, is_active, created_at, is_server_admin) VALUES (?, ?, ?, ?, 1, 0, ?)",
        (uid, name, hash_secret("pw"), role, 1 if server_admin else 0),
    )


def join(conn, hid, uid, role):
    conn.execute("INSERT INTO household_members (household_id, user_id, role, joined_at) VALUES (?, ?, ?, 0)", (hid, uid, role))


def bearer(uid, hid):
    return {"Authorization": f"Bearer {auth.create_access_token(uid, 'x', 'parent', household_id=hid)}"}


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DATA_DIR", tmp_path)
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    ratelimit._attempts.clear()
    db.init_db()
    with get_db() as conn:
        conn.execute("DELETE FROM households")
        conn.execute("DELETE FROM users")
        add_user(conn, "root", "root", "admin", server_admin=True)
        for hid in ("hA", "hB"):
            conn.execute("INSERT INTO households (id, name, owner_id, created_at) VALUES (?, ?, 'root', 0)", (hid, hid))
        for uid, name, role in (("oA", "ownerA", "parent"), ("pA", "parentA", "parent"), ("kA", "Bo", "kid"), ("kA2", "Al", "kid"), ("oB", "ownerB", "parent"), ("kB", "kidB", "kid")):
            add_user(conn, uid, name, role)
        for hid, uid, role in (("hA", "oA", "owner"), ("hA", "pA", "parent"), ("hA", "kA", "kid"), ("hA", "kA2", "kid"), ("hB", "oB", "owner"), ("hB", "kB", "kid")):
            join(conn, hid, uid, role)
    app = FastAPI()
    for r in (routes_auth.router, routes_family.router, routes_children.router, routes_children.me_router, routes_households.router, routes_streams.router, routes_avatar_photos.router):
        app.include_router(r)
    with TestClient(app) as c:
        yield c


def image_bytes(size=(300, 200), fmt="PNG", color=(200, 30, 30)):
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, fmt)
    return buf.getvalue()


def put_photo(client, path, data, who=("pA", "hA"), name="p.png", ctype="image/png"):
    return client.put(path, files={"file": (name, data, ctype)}, headers=bearer(*who))


CHILD = "/api/household/children/kA/avatar-photo"


def stored(tmp_path, uid):
    return tmp_path / "avatars" / f"{uid}.webp"


def test_valid_upload_square_webp_256(client, tmp_path):
    r = put_photo(client, CHILD, image_bytes((300, 200)))
    assert r.status_code == 200, r.text
    assert r.json()["avatarUrl"].startswith("/api/avatars/kA?v=")
    with Image.open(stored(tmp_path, "kA")) as im:
        assert im.format == "WEBP" and im.size == (256, 256)


@pytest.mark.parametrize("fmt,ctype", [("JPEG", "image/jpeg"), ("WEBP", "image/webp")])
def test_other_formats_accepted(client, fmt, ctype):
    assert put_photo(client, CHILD, image_bytes((50, 400), fmt), ctype=ctype).status_code == 200


def test_exif_stripped_and_rotated(client, tmp_path):
    img = Image.new("RGB", (200, 100), (0, 0, 255))
    exif = Image.Exif()
    exif[0x0112] = 6  # rotate 90
    exif[0x010F] = "SecretCamera"
    buf = io.BytesIO()
    img.save(buf, "JPEG", exif=exif)
    assert put_photo(client, CHILD, buf.getvalue(), ctype="image/jpeg").status_code == 200
    with Image.open(stored(tmp_path, "kA")) as im:
        assert not im.getexif()
        assert b"SecretCamera" not in stored(tmp_path, "kA").read_bytes()


def test_non_image_400_and_not_stored(client, tmp_path):
    r = put_photo(client, CHILD, b"<html>not an image</html>", name="x.png")
    assert r.status_code == 400
    assert not stored(tmp_path, "kA").exists()


def test_gif_refused(client, tmp_path):
    r = put_photo(client, CHILD, image_bytes(fmt="GIF"), ctype="image/gif")
    assert r.status_code == 400
    assert not stored(tmp_path, "kA").exists()


def test_bad_file_keeps_existing_photo(client, tmp_path):
    put_photo(client, CHILD, image_bytes())
    before = stored(tmp_path, "kA").read_bytes()
    assert put_photo(client, CHILD, b"junk").status_code == 400
    assert stored(tmp_path, "kA").read_bytes() == before
    assert [p.name for p in (tmp_path / "avatars").iterdir()] == ["kA.webp"]


def test_oversize_413(client, tmp_path):
    r = put_photo(client, CHILD, b"\x89PNG" + b"0" * (avatar_photos.MAX_BYTES + 10))
    assert r.status_code == 413
    assert not stored(tmp_path, "kA").exists()


def test_decompression_bomb_refused(client, tmp_path, monkeypatch):
    monkeypatch.setattr(Image, "MAX_IMAGE_PIXELS", 1000)
    r = put_photo(client, CHILD, image_bytes((200, 200)))
    assert r.status_code == 400
    assert not stored(tmp_path, "kA").exists()


def test_kid_cannot_change_photo(client, tmp_path):
    assert put_photo(client, "/api/me/avatar-photo", image_bytes(), who=("kA", "hA")).status_code == 403
    assert put_photo(client, CHILD, image_bytes(), who=("kA", "hA")).status_code == 403
    assert client.delete("/api/me/avatar-photo", headers=bearer("kA", "hA")).status_code == 403
    assert not stored(tmp_path, "kA").exists()


def test_other_household_child_404(client, tmp_path):
    assert put_photo(client, "/api/household/children/kB/avatar-photo", image_bytes()).status_code == 404
    assert client.delete("/api/household/children/kB/avatar-photo", headers=bearer("pA", "hA")).status_code == 404
    assert not stored(tmp_path, "kB").exists()


def test_adult_own_photo(client, tmp_path):
    assert put_photo(client, "/api/me/avatar-photo", image_bytes(), who=("oA", "hA")).status_code == 200
    assert stored(tmp_path, "oA").exists()
    assert client.delete("/api/me/avatar-photo", headers=bearer("oA", "hA")).status_code == 200
    assert not stored(tmp_path, "oA").exists()


def test_delete_child_photo(client, tmp_path):
    put_photo(client, CHILD, image_bytes())
    r = client.delete(CHILD, headers=bearer("pA", "hA"))
    assert r.status_code == 200 and r.json()["avatarUrl"] is None
    assert not stored(tmp_path, "kA").exists()
    assert client.delete(CHILD, headers=bearer("pA", "hA")).status_code == 200  # idempotent


def test_get_access(client):
    put_photo(client, CHILD, image_bytes())
    ok = client.get("/api/avatars/kA", headers=bearer("kA", "hA"))  # self
    assert ok.status_code == 200 and ok.headers["content-type"] == "image/webp"
    assert ok.headers["cache-control"].startswith("private")
    assert ok.headers["etag"]
    assert client.get("/api/avatars/kA", headers=bearer("kA2", "hA")).status_code == 200  # sibling
    assert client.get("/api/avatars/kA", headers=bearer("pA", "hA")).status_code == 200
    assert client.get("/api/avatars/kA", headers=bearer("root", "hA")).status_code == 200  # server admin
    assert client.get("/api/avatars/kA", headers=bearer("oB", "hB")).status_code == 404  # other household
    assert client.get("/api/avatars/kA").status_code == 401
    assert client.get("/api/avatars/kA2", headers=bearer("pA", "hA")).status_code == 404  # no photo
    assert client.get("/api/avatars/..%2Flantern", headers=bearer("pA", "hA")).status_code == 404


def test_avatar_url_in_payloads(client):
    h = bearer("oA", "hA")
    assert client.get("/api/auth/me", headers=h).json()["user"]["avatarUrl"] is None
    assert client.get("/api/household/children/kA/rules", headers=h).json()["avatarUrl"] is None
    put_photo(client, CHILD, image_bytes())
    put_photo(client, "/api/me/avatar-photo", image_bytes(), who=("oA", "hA"))
    assert client.get("/api/auth/me", headers=h).json()["user"]["avatarUrl"].startswith("/api/avatars/oA?v=")
    assert client.get("/api/household/children/kA/rules", headers=h).json()["avatarUrl"].startswith("/api/avatars/kA?v=")
    members = {m["id"]: m for m in client.get("/api/household", headers=h).json()["members"]}
    assert members["kA"]["avatarUrl"].startswith("/api/avatars/kA?v=")
    assert members["kA2"]["avatarUrl"] is None
    users = {u["id"]: u for u in client.get("/api/admin/users", headers=bearer("root", "hA")).json()["users"]}
    assert users["kA"]["avatarUrl"].startswith("/api/avatars/kA?v=") and users["pA"]["avatarUrl"] is None
    assert client.delete(CHILD, headers=h).json()["avatarUrl"] is None
    assert client.get("/api/household/children/kA/rules", headers=h).json()["avatarUrl"] is None


def test_deleting_user_removes_photo(client, tmp_path):
    put_photo(client, CHILD, image_bytes())
    assert stored(tmp_path, "kA").exists()
    r = client.delete("/api/admin/users/kA", headers=bearer("root", "hA"))
    assert r.status_code == 200, r.text
    assert not stored(tmp_path, "kA").exists()


def test_family_device_can_fetch_only_its_households_photos(client):
    assert put_photo(client, CHILD, image_bytes()).status_code == 200
    assert put_photo(client, "/api/household/children/kB/avatar-photo", image_bytes(), who=("oB", "hB")).status_code == 200
    with get_db() as conn:
        conn.execute(
            "INSERT INTO family_devices (id, token_hash, name, created_by, created_at, household_id) VALUES ('d1', ?, 'tablet', 'oA', 0, 'hA')",
            (routes_family._hash("devtoken"),),
        )
    h = {"X-Lantern-Family": "devtoken"}
    got = client.get("/api/auth/family-device/avatars/kA", headers=h)
    assert got.status_code == 200 and got.headers["content-type"] == "image/webp"
    assert client.get("/api/auth/family-device/avatars/kB", headers=h).status_code == 404
    assert client.get("/api/auth/family-device/avatars/kA2", headers=h).status_code == 404
    assert client.get("/api/auth/family-device/avatars/kA").status_code == 401
    profiles = client.get("/api/auth/profiles", headers=h).json()["profiles"]
    assert next(p for p in profiles if p["id"] == "kA")["avatarUrl"].startswith("/api/auth/family-device/avatars/kA?v=")


def test_server_admin_changes_anyones_photo(client, tmp_path):
    root = ("root", None)
    for uid in ("oB", "kB"):
        path = f"/api/admin/users/{uid}/avatar-photo"
        assert put_photo(client, path, image_bytes(), root).json()["avatarUrl"].startswith(f"/api/avatars/{uid}?v=")
        assert put_photo(client, path, image_bytes()).status_code == 403
        assert client.delete(path, headers=bearer(*root)).json()["avatarUrl"] is None
        assert not stored(tmp_path, uid).exists()
    assert put_photo(client, "/api/admin/users/nobody/avatar-photo", image_bytes(), root).status_code == 404
