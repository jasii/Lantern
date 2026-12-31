from __future__ import annotations

import ipaddress
import logging
import os
import secrets
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
ARCHIVES_DIR = Path(os.environ.get("ARCHIVES_DIR", ROOT_DIR / "archives"))
CACHE_DIR = Path(os.environ.get("CACHE_DIR", ROOT_DIR / ".cache"))
DATA_DIR = Path(os.environ.get("DATA_DIR", ROOT_DIR / "data"))
FRONTEND_DIR = Path(os.environ.get("FRONTEND_DIR", ROOT_DIR / "frontend"))
FRONTEND_DIST = FRONTEND_DIR / "dist"  # built by `pnpm build`
ASSETS_DIR = Path(os.environ.get("ASSETS_DIR", ROOT_DIR / "assets"))
AUDIO_TMP_DIR = Path(os.environ.get("AUDIO_TMP_DIR", "/tmp/lantern_audio_cache"))

DB_PATH = Path(os.environ.get("DB_PATH", str(DATA_DIR / "lantern.db")))

def _jwt_secret() -> str:
    """JWT_SECRET, or a random one kept in the data folder when it is unset or still a placeholder.

    Anyone who knows a published placeholder could sign themselves in as admin.
    """
    value = os.environ.get("JWT_SECRET", "")
    if value and value not in ("change-me-in-production-use-long-random-string", "replace-with-a-64-char-random-secret"):
        if len(value) < 32:
            print("[warn] JWT_SECRET is short; use at least 32 random characters")
        return value
    path = DATA_DIR / "jwt_secret"
    if not path.is_file():
        path.parent.mkdir(parents=True, exist_ok=True)
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as out:
            out.write(secrets.token_hex(32))
    return path.read_text().strip()


JWT_SECRET = _jwt_secret()
JWT_ALGORITHM = "HS256"
JWT_EXPIRE_HOURS = int(os.environ.get("JWT_EXPIRE_HOURS", "720"))  # 30 days
AUTH_COOKIE_NAME = "lantern_session"
FAMILY_COOKIE_NAME = "lantern_family"

ADMIN_USERNAME = os.environ.get("ADMIN_USERNAME", "admin")
ADMIN_PASSWORD = os.environ.get("ADMIN_PASSWORD", "lantern-admin")
# Only good enough for tests: a first start with one of these is refused (see startup_checks.py).
PLACEHOLDER_PASSWORDS = {"", "lantern-admin", "change-this-password"}
ADMIN_PIN = os.environ.get("ADMIN_PIN", "1234")

APP_ORIGIN = os.environ.get("APP_ORIGIN", "http://localhost:8000")
RP_ID = os.environ.get("RP_ID", "localhost")
RP_NAME = os.environ.get("RP_NAME", "Lantern")

AUDIO_CACHE_MAX_BYTES = int(os.environ.get("AUDIO_CACHE_MAX_MB", "300")) * 1024 * 1024
AUDIO_CACHE_TTL_SECONDS = int(os.environ.get("AUDIO_CACHE_TTL_SECONDS", "3600"))
# The largest Audiobookshelf audio file the server will fetch to cut a chapter out of it for a cast device.
CAST_REMOTE_MAX_BYTES = int(os.environ.get("CAST_REMOTE_MAX_MB", "1024")) * 1024 * 1024
# Addresses or networks of your reverse proxy, comma separated. Only they may say who the client is
# (X-Forwarded-For, X-Forwarded-Proto). The default covers loopback, Docker's
# usual networks and this container's own gateway.
DEFAULT_TRUSTED_PROXIES = "127.0.0.1,::1,172.16.0.0/12"


def docker_gateway(route_table: str = "/proc/net/route") -> str | None:
    """This container's own gateway, or None outside Docker. A proxy on the same host reaches the published port
    through it, and Docker may pick a network outside 172.16.0.0/12 (it also uses 192.168.x)."""
    if not Path("/.dockerenv").exists():
        return None
    try:
        rows = [line.split() for line in Path(route_table).read_text().splitlines()[1:]]
        gateway = next(r[2] for r in rows if len(r) > 2 and r[1] == "00000000" and r[2] != "00000000")
        return str(ipaddress.IPv4Address(bytes.fromhex(gateway)[::-1]))
    except (OSError, StopIteration, ValueError):
        return None


def parse_trusted_proxies(raw: str | None) -> list[ipaddress.IPv4Network | ipaddress.IPv6Network]:
    """IPs and CIDRs from a comma separated list; an empty value means the default plus this container's gateway.
    Bad entries are logged and skipped."""
    if not raw or not raw.strip():
        raw = ",".join(filter(None, (DEFAULT_TRUSTED_PROXIES, docker_gateway())))
    networks = []
    for part in raw.split(","):
        part = part.strip()
        if not part:
            continue
        try:
            networks.append(ipaddress.ip_network(part, strict=False))
        except ValueError:
            logging.getLogger("lantern.config").warning("Ignoring invalid TRUSTED_PROXIES entry %r", part)
    return networks


TRUSTED_PROXIES = parse_trusted_proxies(os.environ.get("TRUSTED_PROXIES"))

STREAM_STALE_SECONDS = int(os.environ.get("STREAM_STALE_SECONDS", "90"))

# Measures how loud each book is in the background, so the apps can even out the volume. Set to 0 to turn it off.
LOUDNESS_SCAN = os.environ.get("LOUDNESS_SCAN", "1") != "0"

# Looks up the age ranges of cards that have none, slowly, in the background. Set to 0 to turn it off.
STORE_AGES = os.environ.get("STORE_AGES", "1") != "0"

# The only file kinds ffmpeg may open when it cuts or measures a book. It goes by a file's contents, not its name, and
# a playlist passed off as audio could otherwise make it open other files or addresses.
FFMPEG_AUDIO_FORMATS = "mp3,mov,mp4,m4a,aac,ogg,flac,wav,aiff,asf,matroska,webm"
