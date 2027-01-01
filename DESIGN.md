---
name: Lantern
description: Bright, playful self-hosted audiobook library for children and their parents.
colors:
  cream-bg: "#fff6e6"
  surface: "#ffffff"
  surface-alt: "#ffeccd"
  border: "#f0d9b0"
  indigo-ink: "#2a2150"
  muted-ink: "#5b5478"
  tomato: "#ff5a36"
  tomato-fill: "#cc4015"
  tomato-ink: "#b33609"
  tomato-soft: "#ffe3da"
  danger-ink: "#b91c1c"
  ok-ink: "#15803d"
  dark-bg: "#141418"
  dark-surface: "#1d1d24"
  dark-text: "#f3efe8"
  night-bg: "#0e1433"
  night-surface: "#182046"
  night-accent: "#ff9466"
typography:
  display:
    fontFamily: "Baloo 2, Nunito, system-ui, sans-serif"
    fontWeight: 800
  wordmark:
    fontFamily: "Dongle, Baloo 2, sans-serif"
    fontWeight: 400
  body:
    fontFamily: "system-ui, sans-serif"
rounded:
  panel: "22px"
  pill: "999px"
components:
  button-primary:
    backgroundColor: "{colors.tomato-fill}"
    textColor: "#ffffff"
    rounded: "{rounded.pill}"
  panel:
    backgroundColor: "{colors.surface}"
    textColor: "{colors.indigo-ink}"
    rounded: "{rounded.panel}"
---

# Lantern web design system

Lantern's web app is bright and playful, made for young children and their parents. All tokens live in `frontend/src/styles.css`; theme logic is in `frontend/src/lib/theme.ts`.

## Typeface
- Display: Baloo 2 (variable, 400 to 800), self-hosted in `frontend/src/assets/fonts/`. Used for h1 to h3, category chips and category pills (`--font-display`). Headings are weight 800 and balanced.
- Wordmark: Dongle 400, also self-hosted.
- Body: the system sans stack. Monospace only for times, track numbers and the manifest.
- No web font is loaded from a CDN.

## Themes
Set with `data-theme` on `<html>`; saved as `lantern_theme` / `lantern_appearance` / `lantern_dark_style`.
- Light (default): warm cream `--bg` #fff6e6, white surfaces, deep indigo text #2a2150, tomato accent (`--accent-fill` #cc4015 for filled buttons, `--accent-ink` #b33609 for text on tints).
- Dark: neutral charcoal, same orange accent lifted for contrast.
- Night: deep navy (#0e1433) with a soft peach accent. It is the bedtime theme; the sleep timer (step s8) switches to it.

## Category colours
Six slots, `.cat-0` to `.cat-5`, each a tint (`--cat-bg`) and a readable ink (`--cat-ink`), redefined per theme:
tomato, sunny yellow, grass green, sky blue, grape purple, bubblegum pink.
`categoryClass(name)` in `frontend/src/lib/theme.ts` picks the slot: common names are fixed (story = tomato, music = pink, activities = green, and so on), other names get a steady slot from their letters. Apply the class next to `.chip-btn` or `.category-pill`.

## Shape and depth
- Radius `--radius` 22px for panels and tiles; chips and pills are fully round.
- Shadows have an offset and a soft blur (`--shadow`); no hard offset shadows or coloured halos.
- Browser surfaces are themed: text selection, caret, scrollbar and `accent-color` follow the palette.

## Colors
Values above are the Light theme; Dark and Night redefine the same variables in `frontend/src/styles.css` (`[data-theme="dark"]`, `[data-theme="night"]`). Always use the variable, never the hex.
- Surfaces: `--bg`, `--surface`, `--surface-alt`, `--border`.
- Text: `--text`, `--text-muted`; on filled controls `--on-accent`.
- Accent: `--accent-fill` for filled buttons, `--accent-ink` for accent text on a tint, `--accent-soft` for tints.
- Status: `--danger-ink`, `--ok-ink`.
- Categories: `--cat-0..5-bg/ink`, see Category colours above.

## Components
- Buttons: `.primary-btn` (filled tomato, pill) and `.back-btn` (quiet outline, pill).
- Panels: `.panel` with `.panel-header`, radius `--radius`, one level only (no panel inside a panel).
- Library category chips and category pills use the category slots. The tab chips on Family, Cards and Admin are neutral, with the accent on the selected one.
- Now playing bar: `MiniPlayer`, fixed to the bottom of every page but the player while a card is loaded. `.page-shell.has-mini` sets `--mini-h`; anything else stuck to the bottom adds it to its offset.
- Admin tables and lists reuse `.adm-*` classes; Cards workshop uses `frontend/src/cards/`.

## Rules
- Contrast: body text 4.5:1 or better in every theme; pills and chips use the paired ink on its tint.
- Plain CSS with variables, small components, no new UI libraries.
