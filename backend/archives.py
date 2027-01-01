from __future__ import annotations

import hashlib
import json
import mimetypes
import os
import re
import shutil
import sqlite3
import stat
import subprocess
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any

from fastapi import HTTPException, Request
from fastapi.responses import Response, StreamingResponse

from .config import (
    ARCHIVES_DIR,
    AUDIO_CACHE_MAX_BYTES,
    AUDIO_CACHE_TTL_SECONDS,
    AUDIO_TMP_DIR,
    CACHE_DIR,
)
from .faststart import make_faststart

AUDIO_EXTENSIONS = {".m4a", ".mp3", ".wav", ".aac", ".ogg", ".flac", ".opus"}
INDEX_LOCK = threading.Lock()
AUDIO_LOCKS_GUARD = threading.Lock()
AUDIO_EXTRACT_LOCKS: dict[str, threading.Lock] = {}
IMAGE_EXTENSIONS = (".png", ".jpg", ".jpeg", ".webp", ".gif")
# Bump when indexing logic changes so cached cards are rebuilt.
INDEX_VERSION = 7
# Indexed cards kept in memory, so a stamp is read once: (archives folder, slug) -> (archive, key, card data).
# The key says which archive and stamp file the data came from (_card_key). Only build_library writes here.
_CARDS: dict[tuple[str, str], tuple[Path, tuple[Any, ...], dict[str, Any]]] = {}
# The archives folder _CARDS holds a full scan of; None until the first scan.
_scanned: str | None = None


def get_audio_lock(key: str) -> threading.Lock:
    with AUDIO_LOCKS_GUARD:
        if key not in AUDIO_EXTRACT_LOCKS:
            AUDIO_EXTRACT_LOCKS[key] = threading.Lock()
        return AUDIO_EXTRACT_LOCKS[key]


def slug_for_archive(filename: str) -> str:
    digest = hashlib.sha1(filename.encode("utf-8")).hexdigest()[:12]
    safe = re.sub(r"[^a-zA-Z0-9_-]+", "-", Path(filename).stem).strip("-").lower()[:40]
    return f"{safe}-{digest}" if safe else digest


def list_7z_members(archive_path: Path) -> list[str]:
    proc = subprocess.run(
        ["bsdtar", "-tf", str(archive_path)],
        capture_output=True,
        text=True,
        check=True,
    )
    return [line.rstrip("\r\n") for line in proc.stdout.splitlines() if line.strip()]


MAX_ARCHIVE_ENTRIES = 5000
MAX_UNPACKED_BYTES = 20 * 1024**3
# Everything but the audio is unpacked when a card is indexed, and the text files are read whole.
MAX_UNPACKED_EXTRAS = 500 * 1024**2
MAX_UNPACKED_TEXT = 10 * 1024**2
TEXT_EXTENSIONS = {".txt", ".json"}
# A line of `bsdtar -tv`: mode, links, owner, group, size, date and name.
_LISTED = re.compile(r"^\S{10,11}\s+\d+\s+\S+\s+\S+\s+(\d+)\s+\S+\s+\S+\s+\S+\s(.+)$")


def check_upload_contents(archive_path: Path) -> None:
    """Raise ValueError when an uploaded file is not a .7z or would unpack to more than a card could need.

    Only a real .7z is accepted: its header states every size, which other formats may leave out.
    """
    with archive_path.open("rb") as f:
        is_7z = f.read(6) == b"7z\xbc\xaf\x27\x1c"
    proc = subprocess.run(["bsdtar", "-tvf", str(archive_path)], capture_output=True, text=True, errors="replace") if is_7z else None
    if not proc or proc.returncode != 0:
        raise ValueError("Invalid or corrupted .7z archive")
    lines = [line for line in proc.stdout.splitlines() if line.strip()]
    if len(lines) > MAX_ARCHIVE_ENTRIES:
        raise ValueError(f"That archive has too many files (at most {MAX_ARCHIVE_ENTRIES})")
    total = extras = 0
    for line in lines:
        listed = _LISTED.match(line)
        if not listed or line[0] not in "-d":  # links and devices have no place in a card
            raise ValueError("Invalid or corrupted .7z archive")
        size, name = int(listed[1]), listed[2]
        total += size
        if is_audio_member(name):
            continue
        extras += size
        if size > MAX_UNPACKED_TEXT and Path(name).suffix.lower() in TEXT_EXTENSIONS:
            raise ValueError("That archive is too large when unpacked")
    if total > MAX_UNPACKED_BYTES or extras > MAX_UNPACKED_EXTRAS:
        raise ValueError("That archive is too large when unpacked")


def is_audio_member(member: str) -> bool:
    norm = member.replace("\\", "/").strip("/")
    parts = norm.split("/")
    if "audio_files" in parts:
        return True
    return Path(norm).suffix.lower() in AUDIO_EXTENSIONS


def remove_unsafe_entries(root: Path) -> None:
    """Delete everything an archive unpacked that is not a plain folder or file.

    A symlink or hard link could point at a file outside the cache, such as the database.
    """
    os.chmod(root, stat.S_IMODE(os.lstat(root).st_mode) | stat.S_IRWXU)
    with os.scandir(root) as entries:
        for entry in list(entries):
            info = entry.stat(follow_symlinks=False)
            if stat.S_ISDIR(info.st_mode):
                remove_unsafe_entries(Path(entry.path))
            elif not stat.S_ISREG(info.st_mode) or info.st_nlink > 1:
                os.unlink(entry.path)


def safe_extract_members(archive_path: Path, members: list[str], dest_dir: Path) -> None:
    if not members:
        return
    dest_dir.mkdir(parents=True, exist_ok=True)
    chunk_size = 100
    for i in range(0, len(members), chunk_size):
        chunk = members[i : i + chunk_size]
        try:
            # "--" keeps a member named like an option (--use-compress-program=...) a plain name.
            subprocess.run(
                ["bsdtar", "-xf", str(archive_path), "-C", str(dest_dir), "--", *chunk],
                capture_output=True,
                text=True,
                check=True,
            )
        finally:
            remove_unsafe_entries(dest_dir)


def parse_kv_block(text: str) -> dict[str, str]:
    out: dict[str, str] = {}
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or "::" not in line:
            continue
        k, v = line.split("::", 1)
        out[k.strip()] = v.strip()
    return out


def parse_tracks(text: str) -> list[dict[str, Any]]:
    tracks: list[dict[str, Any]] = []
    for block in re.split(r"\r?\n\s*\r?\n", text.strip()):
        if not block.strip():
            continue
        kv = parse_kv_block(block)
        if "TrackNumber" not in kv:
            continue
        num = int(kv["TrackNumber"])
        title = kv.get("Title", f"Track {num}")
        duration = float(kv.get("Duration", "0") or 0)
        tracks.append({"num": num, "title": title, "duration": duration})
    return tracks


def find_card_root(files_dir: Path) -> Path:
    for candidate in ["card.txt", "manifest.json", "tracks.txt"]:
        matches = list(files_dir.rglob(candidate))
        if matches:
            return matches[0].parent
    return files_dir


def match_audio_member(audio_members: list[str], track_num: int, title: str) -> str | None:
    # The number may be padded ("01 - "), as Lantern writes it.
    exact_re = re.compile(rf"/0*{track_num} - {re.escape(title)}\.m4a$")
    for m in audio_members:
        norm = "/" + m.replace("\\", "/").lstrip("/")
        if exact_re.search(norm):
            return m
    prefix_re = re.compile(rf"(?:^|/)0*{track_num}\s*-\s*[^/]*$", re.IGNORECASE)
    for m in audio_members:
        if prefix_re.search(m.replace("\\", "/")):
            return m
    return None


def tidy_title(title: str) -> str:
    """Turn a studio file name such as "1_Brain_Snacks.wav" into a readable title."""
    stem, dot, ext = title.strip().rpartition(".")
    if dot and ext.lower() in {"wav", "mp3", "m4a", "aac", "flac", "aif", "aiff"}:
        title = stem
    return " ".join(title.replace("_", " ").split())


def playlist_track_info(raw_playlist: str, raw_map: str) -> dict[str, dict[str, Any]]:
    """Titles and durations from playlist.json, keyed by audio path through restoration-map.json."""
    info: dict[str, dict[str, Any]] = {}
    try:
        chapters = json.loads(raw_playlist)["content"]["chapters"]
        entries = json.loads(raw_map)["audio"]
    except (ValueError, KeyError, TypeError):
        return info
    for entry in entries if isinstance(entries, list) else []:
        try:
            track = chapters[entry["chapterIndex"]]["tracks"][entry["trackIndex"]]
            info[entry["path"]] = {
                "title": tidy_title(track.get("title") or ""),
                "duration": float(track.get("duration") or 0),
            }
        except (ValueError, KeyError, IndexError, TypeError, AttributeError):
            continue
    return info


def find_image(images_dir: Path, pattern: str) -> Path | None:
    """First image whose file stem matches pattern. Card dumps name images differently."""
    if not images_dir.is_dir():
        return None
    regex = re.compile(pattern, re.IGNORECASE)
    for f in sorted(images_dir.iterdir()):
        if f.suffix.lower() in IMAGE_EXTENSIONS and regex.fullmatch(f.stem):
            return f
    return None


def cache_url(path: Path) -> str:
    return "/cache/" + "/".join(urllib.parse.quote(p) for p in path.relative_to(CACHE_DIR).parts)


def _index_is_current(stamp: dict[str, Any]) -> bool:
    # Version 6 rebuilds every card: older caches may hold links, or text read through them.
    return stamp.get("version") == INDEX_VERSION


def _card_key(archive: os.stat_result, stamp_file: Path) -> tuple[Any, ...] | None:
    """What kept card data depends on; None when there is no stamp file."""
    try:
        stamp = stamp_file.stat()
    except OSError:
        return None
    return (INDEX_VERSION, archive.st_mtime_ns, archive.st_size, str(stamp_file), stamp.st_mtime_ns, stamp.st_size)


def _copy_card(card: dict[str, Any]) -> dict[str, Any]:
    """A copy a caller may change: the card, its details and each track. `manifest` and `raw` are shared, so only read them."""
    return {**card, "card": dict(card["card"]), "tracks": [dict(t) for t in card["tracks"]]}


def _keep_card(archive_path: Path, key: tuple[Any, ...] | None, card: dict[str, Any]) -> dict[str, Any]:
    if key:
        _CARDS[(str(ARCHIVES_DIR), card["slug"])] = (archive_path, key, card)
    return _copy_card(card)


def _kept_card(slug: str) -> dict[str, Any] | None:
    """The card from memory, when its archive and stamp are as they were."""
    entry = _CARDS.get((str(ARCHIVES_DIR), slug))
    if not entry:
        return None
    archive_path, key, card = entry
    try:
        archive = archive_path.stat()
    except OSError:
        return None
    return _copy_card(card) if _card_key(archive, CACHE_DIR / slug / ".stamp.json") == key else None


def audio_version(changed_at: Any) -> int:
    """TracksChangedAt as the last part of an audio address; 0 when the tracks never changed."""
    try:
        return int(float(changed_at or 0) * 1000)
    except (ValueError, OverflowError):
        return 0


def index_single_archive(archive_path: Path) -> dict[str, Any] | None:
    stat = archive_path.stat()
    slug = slug_for_archive(archive_path.name)
    card_cache = CACHE_DIR / slug
    stamp_file = card_cache / ".stamp.json"
    files_dir = card_cache / "files"

    kept = _kept_card(slug)
    if kept:
        return kept

    # Taken before the read, so a stamp changed meanwhile is read again next time.
    key = _card_key(stat, stamp_file)
    if key:
        try:
            stamp = json.loads(stamp_file.read_text(encoding="utf-8"))
            if (
                _index_is_current(stamp)
                and stamp.get("mtime_ns") == stat.st_mtime_ns
                and stamp.get("size") == stat.st_size
                and stamp.get("card_data")
            ):
                return _keep_card(archive_path, key, stamp["card_data"])
        except Exception:
            pass

    if card_cache.exists():
        shutil.rmtree(card_cache, ignore_errors=True)
    card_cache.mkdir(parents=True, exist_ok=True)

    members = list_7z_members(archive_path)
    non_audio = [m for m in members if not m.endswith("/") and not is_audio_member(m)]
    audio_members = [m for m in members if not m.endswith("/") and is_audio_member(m)]

    safe_extract_members(archive_path, non_audio, files_dir)
    card_root = find_card_root(files_dir)

    raw_card = (card_root / "card.txt").read_text(encoding="utf-8", errors="replace") if (card_root / "card.txt").exists() else ""
    raw_tracks = (card_root / "tracks.txt").read_text(encoding="utf-8", errors="replace") if (card_root / "tracks.txt").exists() else ""
    raw_manifest = (card_root / "manifest.json").read_text(encoding="utf-8", errors="replace") if (card_root / "manifest.json").exists() else "{}"
    raw_playlist = (card_root / "playlist.json").read_text(encoding="utf-8", errors="replace") if (card_root / "playlist.json").exists() else "{}"

    card_meta = parse_kv_block(raw_card)
    if not card_meta.get("Title"):
        card_meta["Title"] = archive_path.stem

    try:
        manifest_json = json.loads(raw_manifest)
    except Exception:
        manifest_json = {"files": {}}

    tracks = parse_tracks(raw_tracks)
    if not tracks and audio_members:
        map_file = card_root / "restoration-map.json"
        raw_map = map_file.read_text(encoding="utf-8", errors="replace") if map_file.exists() else "{}"
        info = playlist_track_info(raw_playlist, raw_map)
        for idx, m in enumerate(sorted(audio_members), start=1):
            known = info.get(f"audio_files/{Path(m).name}", {})
            tracks.append(
                {
                    "num": idx,
                    "title": known.get("title") or Path(m).stem,
                    "duration": known.get("duration", 0.0),
                    # These names need not follow "1 - Title", so matching by name could miss them.
                    "member": m,
                }
            )

    rel_root = card_root.relative_to(CACHE_DIR).as_posix()

    images_dir = card_root / "images"
    # cover_image.png, cover.png or 0011-cover_image.png
    cover_path = find_image(images_dir, r"(\d+-)?cover(_image)?")
    cover_url = cache_url(cover_path) if cover_path else None

    enriched_tracks = []
    for t in tracks:
        num = t["num"]
        # 1.png, 0000-01.png, or zero-based visual-0000.png
        icon_file = find_image(images_dir, rf"(\d{{4}}-)?0*{num}|visual-{num - 1:04d}")
        icon_url = cache_url(icon_file) if icon_file else None

        audio_member = t.get("member") or match_audio_member(audio_members, num, t["title"])
        audio_rel = f"audio_files/{Path(t['member']).name}" if t.get("member") else f"audio_files/{num} - {t['title']}.m4a"
        if not t.get("member") and audio_member:
            # Files that are not .m4a (an .mp3, say) are listed in the manifest under their own names.
            audio_rel = f"audio_files/{Path(audio_member).name}"
        file_info = manifest_json.get("files", {}).get(audio_rel, {})

        enriched_tracks.append(
            {
                "num": num,
                "title": t["title"],
                "duration": t["duration"],
                "iconUrl": icon_url,
                "audioMember": audio_member,
                "audioUrl": f"/api/audio/{slug}/{num}",
                "audioFileName": Path(audio_member).name if audio_member else f"{num} - {t['title']}.m4a",
                "bytes": file_info.get("bytes"),
                "sha256": file_info.get("sha256"),
            }
        )

    # Players cache audio by address: once a card's tracks have changed, the address says which set it is.
    version = audio_version(card_meta.get("TracksChangedAt"))
    if version and len(enriched_tracks) > 1:
        for t in enriched_tracks:
            t["audioUrl"] += f"/{version}"

    card_data = {
        "slug": slug,
        "archiveName": archive_path.name,
        "archiveSize": stat.st_size,
        "downloadUrl": "/archives/" + urllib.parse.quote(archive_path.name),
        "coverUrl": cover_url,
        "cacheRoot": rel_root,
        "card": card_meta,
        "tracks": enriched_tracks,
        "manifest": manifest_json,
        "raw": {
            "card": raw_card,
            "tracks": raw_tracks,
            "manifest": raw_manifest,
            "playlist": raw_playlist,
        },
    }

    stamp_file.write_text(
        json.dumps(
            {
                "version": INDEX_VERSION,
                "mtime_ns": stat.st_mtime_ns,
                "size": stat.st_size,
                "archiveName": archive_path.name,
                "card_data": card_data,
            },
            indent=2,
        ),
        encoding="utf-8",
    )
    return _keep_card(archive_path, _card_key(stat, stamp_file), card_data)


def indexed_cards() -> list[dict[str, Any]]:
    """The archive cards as last indexed, without edits and without scanning. Only read them."""
    folder = str(ARCHIVES_DIR)
    return [card for (where, _), (_, _, card) in list(_CARDS.items()) if where == folder]


def remembered_library() -> list[dict[str, Any]]:
    """The library as last scanned, with today's edits, without looking at the archives again. Only read the cards.

    For pages that only show details of cards (titles, covers, lengths): a scan checks every archive on the disk and
    makes requests wait for each other. An archive that changed on the disk shows after the next scan. The first call
    after a start scans. Store ages and small covers (`thumbUrl`) are left out.
    """
    if _scanned != str(ARCHIVES_DIR):
        return build_library()
    from .abs_cards import load_cards
    from .card_overrides import apply_overrides
    from .db import get_db

    cards = indexed_cards() + load_cards()
    with get_db() as db:
        return apply_overrides(cards, db)


def build_library() -> list[dict[str, Any]]:
    global _scanned
    with INDEX_LOCK:
        ARCHIVES_DIR.mkdir(parents=True, exist_ok=True)
        CACHE_DIR.mkdir(parents=True, exist_ok=True)

        archives = sorted(
            (p for p in ARCHIVES_DIR.glob("*.7z") if not p.name.startswith(".")),
            key=lambda p: p.name.lower(),
        )
        active_slugs = {slug_for_archive(p.name) for p in archives}
        for kept in list(_CARDS):
            if kept[0] != str(ARCHIVES_DIR) or kept[1] not in active_slugs:
                del _CARDS[kept]
        from .abs_cards import load_cards_checked

        # Cards made from Audiobookshelf books keep their artwork in the same cache.
        abs_library, abs_ok = load_cards_checked()
        active_slugs |= {c["slug"] for c in abs_library}

        for entry in CACHE_DIR.iterdir():
            # art-previews holds pictures the AI made, waiting to be applied (image_gen.py); it is not a card.
            if entry.is_dir() and entry.name not in active_slugs and entry.name != "art-previews":
                # A card being made writes its picture just after its row; give it a minute before it counts as gone.
                if entry.name.startswith("abs-") and (not abs_ok or time.time() - entry.stat().st_mtime < 60):
                    # Not reading the card list this time (abs_ok): never delete their pictures on a guess.
                    continue
                shutil.rmtree(entry, ignore_errors=True)

        cards: list[dict[str, Any]] = []
        for archive in archives:
            try:
                card = index_single_archive(archive)
                if card:
                    cards.append(card)
            except Exception as exc:
                print(f"[warn] Failed to index {archive.name}: {exc}")
        _scanned = str(ARCHIVES_DIR)
        from .db import get_db

        cards.extend(abs_library)
        with get_db() as db:
            cards = _with_edits(cards, db)
            from .card_refresh import prune

            prune(db)
        from .parental import record_first_seen
        from .thumbnails import attach_cards_thumb

        record_first_seen(cards)
        return attach_cards_thumb(cards)


def _with_edits(cards: list[dict[str, Any]], db: sqlite3.Connection) -> list[dict[str, Any]]:
    from .card_overrides import apply_overrides
    from .store_ages import apply_store_ages

    # Store ages after the edits, so an admin's age (and an archive's own) wins over the store's.
    return apply_store_ages(apply_overrides(cards, db), db)


def _one_card(slug: str) -> dict[str, Any] | None:
    """One card as build_library returns it, without scanning or waiting for a scan. None when only a scan can tell."""
    from .abs_cards import card_dict, get_row
    from .db import get_db
    from .thumbnails import attach_card_thumb

    card = _kept_card(slug)
    try:
        with get_db() as db:
            # A card no scan has recorded yet is left to build_library, which records it and shares it.
            if not db.execute("SELECT 1 FROM card_first_seen WHERE card_slug = ?", (slug,)).fetchone():
                return None
            if not card:
                row = get_row(db, slug)
                if not row:
                    return None
                card = card_dict(row)
            card = _with_edits([card], db)[0]
    except sqlite3.OperationalError:  # tables not made yet, or a locked database
        return None
    return attach_card_thumb(card)


def get_card_by_slug(slug: str) -> dict[str, Any] | None:
    return _one_card(slug) or next((c for c in build_library() if c["slug"] == slug), None)


def cleanup_expired_audio_cache() -> int:
    if not AUDIO_TMP_DIR.exists():
        return 0
    now = time.time()
    removed = 0
    for f in AUDIO_TMP_DIR.rglob("*"):
        if not f.is_file() or f.name.startswith("_tmp_"):
            continue
        try:
            if now - f.stat().st_mtime > AUDIO_CACHE_TTL_SECONDS:
                f.unlink()
                removed += 1
        except OSError:
            pass
    for d in AUDIO_TMP_DIR.iterdir():
        if d.is_dir():
            try:
                if not any(d.iterdir()):
                    d.rmdir()
            except OSError:
                pass
    return removed


def evict_audio_cache_if_needed() -> None:
    cleanup_expired_audio_cache()
    if not AUDIO_TMP_DIR.exists():
        return
    files = [p for p in AUDIO_TMP_DIR.rglob("*") if p.is_file() and not p.name.startswith("_tmp_")]
    total = sum(p.stat().st_size for p in files)
    if total <= AUDIO_CACHE_MAX_BYTES:
        return
    files.sort(key=lambda p: p.stat().st_mtime)
    # The newest file was just made for someone, so it stays even when it is over the limit by itself.
    for f in files[:-1]:
        if total <= AUDIO_CACHE_MAX_BYTES * 0.8:
            break
        sz = f.stat().st_size
        try:
            f.unlink()
            total -= sz
        except OSError:
            pass


def _extract_member(archive_path: Path, member: str, dest: Path) -> None:
    """Unpack one file. 7z stops once it has the file and decodes faster than bsdtar."""
    with dest.open("wb") as out:
        try:
            subprocess.run(
                ["7z", "e", "-so", "-spd", "--", str(archive_path), member],
                stdout=out,
                stderr=subprocess.DEVNULL,
            )
        except FileNotFoundError:  # no 7z on this machine: bsdtar below does the job
            pass
    if dest.stat().st_size > 0:
        return
    # bsdtar listed the name, so it can find names that 7z spells differently.
    with dest.open("wb") as out:
        subprocess.run(
            ["bsdtar", "-xOqf", str(archive_path), "--", member],
            stdout=out,
            stderr=subprocess.DEVNULL,
            check=True,
        )


# One at a time, so getting ahead never slows down the track someone is waiting for by much.
_PREFETCH = ThreadPoolExecutor(max_workers=1, thread_name_prefix="prefetch")


def _prefetch_next(card: dict[str, Any], track_num: int) -> None:
    nums = [t["num"] for t in card["tracks"]]
    following = nums[nums.index(track_num) + 1 :][:1]

    def run(num: int) -> None:
        try:
            ensure_audio_extracted(card["slug"], num, prefetch=False)
        except Exception as exc:
            print(f"[warn] Could not prepare {card['slug']} track {num}: {exc}")

    for num in following:
        _PREFETCH.submit(run, num)


def ensure_audio_extracted(
    slug: str, track_num: int, prefetch: bool = True
) -> tuple[dict[str, Any], dict[str, Any], Path] | None:
    """Unpack a track into the cache, then get the next one ready in the background."""
    card = get_card_by_slug(slug)
    if not card:
        return None
    track = next((t for t in card["tracks"] if t["num"] == track_num), None)
    if not track or not track.get("audioMember"):
        return None

    archive_path = ARCHIVES_DIR / card["archiveName"]
    if not archive_path.exists():
        return None

    member = track["audioMember"]
    ext = Path(member).suffix or ".m4a"
    dest_file = AUDIO_TMP_DIR / slug / f"{track_num}{ext}"

    lock = get_audio_lock(f"{slug}:{track_num}")
    with lock:
        if dest_file.exists() and dest_file.stat().st_size > 0:
            os.utime(dest_file, None)
        else:
            dest_file.parent.mkdir(parents=True, exist_ok=True)
            tmp_file = dest_file.with_name(f"_tmp_{dest_file.name}")
            try:
                _extract_member(archive_path, member, tmp_file)
                if tmp_file.stat().st_size == 0:
                    return None
                if ext.lower() in (".m4a", ".mp4"):
                    make_faststart(tmp_file)
                os.utime(tmp_file, None)
                tmp_file.replace(dest_file)
            finally:
                tmp_file.unlink(missing_ok=True)
            evict_audio_cache_if_needed()

    if prefetch:
        _prefetch_next(card, track_num)
    return card, track, dest_file


def build_range_response(request: Request, file_path: Path, download_name: str | None = None) -> Response:
    if not file_path.is_file():
        raise HTTPException(status_code=404, detail="File not found")

    if str(file_path.resolve()).startswith(str(AUDIO_TMP_DIR.resolve())):
        try:
            os.utime(file_path, None)
        except OSError:
            pass

    file_size = file_path.stat().st_size
    ctype, _ = mimetypes.guess_type(str(file_path))
    if not ctype:
        if file_path.suffix.lower() == ".m4a":
            ctype = "audio/mp4"
        elif file_path.suffix.lower() == ".7z":
            ctype = "application/x-7z-compressed"
        else:
            ctype = "application/octet-stream"

    range_header = request.headers.get("range")
    start = 0
    end = file_size - 1
    status_code = 200

    if range_header:
        m = re.match(r"bytes=(\d*)-(\d*)", range_header.strip())
        if m:
            start_str, end_str = m.group(1), m.group(2)
            if start_str == "" and end_str != "":
                suffix_len = int(end_str)
                start = max(0, file_size - suffix_len)
            else:
                start = int(start_str) if start_str else 0
                end = int(end_str) if end_str else file_size - 1

            if start >= file_size or end < start:
                return Response(
                    status_code=416,
                    headers={"Content-Range": f"bytes */{file_size}"},
                )
            end = min(end, file_size - 1)
            status_code = 206

    length = end - start + 1
    headers = {
        "Accept-Ranges": "bytes",
        "Content-Length": str(length),
    }
    if status_code == 206:
        headers["Content-Range"] = f"bytes {start}-{end}/{file_size}"
    if download_name:
        headers["Content-Disposition"] = f'attachment; filename="{download_name}"'

    def file_iterator():
        with file_path.open("rb") as f:
            f.seek(start)
            remaining = length
            while remaining > 0:
                chunk = f.read(min(65536, remaining))
                if not chunk:
                    break
                remaining -= len(chunk)
                yield chunk

    return StreamingResponse(
        file_iterator(),
        status_code=status_code,
        media_type=ctype,
        headers=headers,
    )
