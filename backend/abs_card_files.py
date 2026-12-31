"""The manifest and raw files of an Audiobookshelf card, for the card page.

An uploaded card keeps manifest.json, playlist.json, card.txt and tracks.txt inside its archive. An Audiobookshelf card
has no archive, so the same four files are built here when asked for, in the format abs_export writes, and never stored:
they always match later edits. The audio checksums come from abs_audio_hashes (null until known). Nothing here holds
the server's address, key, item id or file ids.
"""
from __future__ import annotations

import hashlib
import json
from typing import Any

from . import abs_audio_hashes, abs_cards
from .abs_export import _MIME_EXT, card_txt, manifest_json, playlist_json, sanitize_name, track_number, tracks_txt
from .card_overrides import apply_track_titles
from .chapters import chapterize
from .db import get_db


def _entry(data: bytes) -> dict[str, Any]:
    return {"sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data)}


def audio_name(num: int, total: int, stored: dict[str, Any]) -> str:
    kind = (stored.get("mimeType") or "").split(";")[0].strip().lower()
    return f"audio_files/{track_number(num, total)} - {sanitize_name(stored.get('title') or '', f'Track {num}')}{_MIME_EXT.get(kind, '.m4a')}"


def build(card: dict[str, Any]) -> dict[str, Any] | None:
    """{"manifest", "raw": {manifest, playlist, card, tracks}, "hashing"} for an Audiobookshelf card (the library's card
    dict, so renamed tracks are applied). None when it is not one."""
    slug = card["slug"]
    with get_db() as db:
        row = abs_cards.get_row(db, slug)
        if not row:
            return None
        stored = json.loads(row["tracks"] or "[]")
        have = abs_audio_hashes.known(db, row["source_id"], row["item_id"])
        hashing = abs_audio_hashes.has_pending(db, row["source_id"], row["item_id"], stored)
        shown = apply_track_titles(chapterize(card))["tracks"]
        icons = {n: abs_cards.track_icon_bytes(db, slug, n) for n in range(1, len(shown) + 1)}

    texts = {
        "card.txt": card_txt(row),
        "tracks.txt": tracks_txt([(t["num"], t["title"], float(t.get("duration") or 0)) for t in shown]),
        "playlist.json": playlist_json(row),
    }
    files: dict[str, dict[str, Any]] = {}
    # Each Audiobookshelf audio file once (a one-file book is one entry, not one per chapter). Until the checksum is
    # known it is null; the size is the one Audiobookshelf reported.
    for i, t in enumerate(stored):
        files[audio_name(i + 1, len(stored), t)] = {"sha256": abs_audio_hashes.checksum(have, t), "bytes": int(t.get("size") or 0) or None}
    for name, text in texts.items():
        files[name] = _entry(text.encode("utf-8"))
    cover = row["cover_path"]
    if cover:
        try:
            files["images/cover_image.jpg"] = _entry((abs_cards.CACHE_DIR / slug / cover).read_bytes())
        except OSError:
            pass
    for num, png in icons.items():
        if png:
            files[f"images/{num}.png"] = _entry(png)

    manifest = manifest_json(row["card_id"], dict(sorted(files.items())))
    return {
        "manifest": json.loads(manifest),
        "raw": {"manifest": manifest, "playlist": texts["playlist.json"], "card": texts["card.txt"], "tracks": texts["tracks.txt"]},
        "hashing": hashing,
    }
