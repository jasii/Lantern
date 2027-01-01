"""Move an MP4's index (moov) ahead of its audio so playback can begin with the first bytes."""
from __future__ import annotations

import os
import shutil
import struct
from pathlib import Path

_CONTAINERS = {b"moov", b"trak", b"mdia", b"minf", b"stbl"}


def _boxes(data: bytes | bytearray, start: int, end: int):
    """Yield (type, body start, box end) for the boxes in data[start:end]."""
    while start < end:
        size, kind = struct.unpack_from(">I4s", data, start)
        if size < 8 or start + size > end:
            raise ValueError("unsupported box")
        yield kind, start + 8, start + size
        start += size


def _shift_offsets(moov: bytearray, start: int, end: int, by: int) -> None:
    for kind, body, box_end in _boxes(moov, start, end):
        if kind in _CONTAINERS:
            _shift_offsets(moov, body, box_end, by)
        elif kind in (b"stco", b"co64"):
            count = struct.unpack_from(">I", moov, body + 4)[0]
            fmt = f">{count}{'I' if kind == b'stco' else 'Q'}"
            offsets = struct.unpack_from(fmt, moov, body + 8)
            struct.pack_into(fmt, moov, body + 8, *(o + by for o in offsets))


def make_faststart(path: Path) -> bool:
    """Rewrite path in place when its index trails the audio. Anything unusual is left untouched."""
    tmp = path.with_name(path.name + ".fast")
    try:
        size = path.stat().st_size
        top: list[tuple[bytes, int, int]] = []
        with path.open("rb") as src:
            pos = 0
            while pos < size:
                src.seek(pos)
                length, kind = struct.unpack(">I4s", src.read(8))
                if length == 1:
                    length = struct.unpack(">Q", src.read(8))[0]
                elif length == 0:
                    length = size - pos
                if length < 8 or pos + length > size:
                    return False
                top.append((kind, pos, length))
                pos += length

            kinds = [k for k, _, _ in top]
            if kinds[0] != b"ftyp" or kinds.count(b"moov") != 1 or kinds.count(b"mdat") != 1 or b"moof" in kinds:
                return False
            # Only the plain layout where the index is the very last box.
            if kinds[-1] != b"moov":
                return False

            _, moov_pos, moov_len = top[-1]
            src.seek(moov_pos)
            moov = bytearray(src.read(moov_len))
            _shift_offsets(moov, 0, len(moov), moov_len)

            head = top[0][2]
            with tmp.open("wb") as out:
                src.seek(0)
                out.write(src.read(head))
                out.write(moov)
                left = moov_pos - head
                while left:
                    chunk = src.read(min(left, 1024 * 1024))
                    if not chunk:
                        raise ValueError("truncated file")
                    out.write(chunk)
                    left -= len(chunk)
        shutil.copystat(path, tmp)
        os.replace(tmp, path)
        return True
    except (OSError, ValueError, struct.error):
        tmp.unlink(missing_ok=True)
        return False
