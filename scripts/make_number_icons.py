"""Draws the default track icons: the numbers 1 to 100 as 16x16 pixel art, into backend/number_icons/<n>.png.

Run from the repo root: uv run --with pillow python scripts/make_number_icons.py
The files are committed; run this again only to change how they look.
"""
from pathlib import Path

from PIL import Image

OUT = Path(__file__).resolve().parent.parent / "backend" / "number_icons"

# Bold 6x10 digits for 1 to 99.
BOLD = {
    "0": ".####. ###### ##..## ##..## ##..## ##..## ##..## ##..## ###### .####.",
    "1": "..##.. .###.. ####.. ..##.. ..##.. ..##.. ..##.. ..##.. ###### ######",
    "2": ".####. ###### ##..## ....## ...### ..###. .###.. ###... ###### ######",
    "3": "#####. ###### ....## ....## .####. .####. ....## ....## ###### #####.",
    "4": "##..## ##..## ##..## ##..## ###### ###### ....## ....## ....## ....##",
    "5": "###### ###### ##.... ##.... #####. ###### ....## ....## ###### #####.",
    "6": ".####. #####. ##.... ##.... #####. ###### ##..## ##..## ###### .####.",
    "7": "###### ###### ....## ....## ...##. ...##. ..##.. ..##.. ..##.. ..##..",
    "8": ".####. ###### ##..## ##..## .####. .####. ##..## ##..## ###### .####.",
    "9": ".####. ###### ##..## ##..## ###### .##### ....## ....## .##### .####.",
}
# Narrow digits, only for 100.
NARROW = {
    "1": ".## ### .## .## .## .## .## .## ### ###",
    "0": ".##. #### #..# #..# #..# #..# #..# #..# #### .##.",
}
# (tile, highlight along the top, shade along the bottom). Neighbouring numbers get clearly different colours.
COLORS = [
    ("#d63a3a", "#f06a60", "#9c2430"),
    ("#2b6fd6", "#5a9bf2", "#1c4a9c"),
    ("#c75a12", "#ee8a3c", "#8f3c0c"),
    ("#7a45c9", "#a377e8", "#532a94"),
    ("#23854a", "#4db573", "#155c33"),
    ("#d13b86", "#f070ae", "#96245d"),
    ("#12808c", "#3cb0b8", "#0a5863"),
    ("#8a5a2e", "#b88652", "#5f3a1a"),
    ("#4a50c4", "#7a82ec", "#2f338c"),
    ("#5f7d14", "#8cae38", "#41570a"),
]
WHITE = (255, 255, 255, 255)


def rgba(value: str) -> tuple[int, int, int, int]:
    return (int(value[1:3], 16), int(value[3:5], 16), int(value[5:7], 16), 255)


def draw(number: int) -> Image.Image:
    tile, light, dark = (rgba(c) for c in COLORS[(number - 1) % len(COLORS)])
    img = Image.new("RGBA", (16, 16), (0, 0, 0, 0))
    for y in range(16):
        inset = {0: 2, 1: 1, 14: 1, 15: 2}.get(y, 0)
        for x in range(inset, 16 - inset):
            img.putpixel((x, y), light if y == 0 else dark if y >= 14 else tile)
    text = str(number)
    glyphs = [(NARROW if len(text) == 3 else BOLD)[c].split() for c in text]
    width = sum(len(g[0]) for g in glyphs) + len(glyphs) - 1
    left = (16 - width) // 2
    for glyph in glyphs:
        for y, row in enumerate(glyph):
            for x, dot in enumerate(row):
                if dot == "#":
                    img.putpixel((left + x, 3 + y), WHITE)
        left += len(glyph[0]) + 1
    return img


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    for n in range(1, 101):
        draw(n).save(OUT / f"{n}.png", "PNG")
    print(f"Wrote 100 icons to {OUT}")
