export interface Kid {
  id: string;
  username: string;
  avatar?: string | null;
  /** The photo, when one is set: /api/avatars/<id>?v=<mtime>. */
  avatarUrl?: string | null;
  color?: string | null;
}

// Bright fallbacks for kids a parent hasn't coloured yet; white initials stay readable on all of them.
const FALLBACK_COLORS = ["#e8590c", "#1971c2", "#2f9e44", "#c2255c", "#7048e8", "#0c8599", "#d9480f", "#a61e4d"];

const HEX = /^#[0-9a-fA-F]{6}$/;

export function isHexColor(value: string): boolean {
  return HEX.test(value);
}

/** The circle's colour: the parent's choice, or a steady one per name. */
export function kidColor(kid: Pick<Kid, "username" | "color">): string {
  if (kid.color && HEX.test(kid.color)) return kid.color;
  const hash = [...kid.username.toLowerCase()].reduce((h, c) => (h * 31 + c.codePointAt(0)!) >>> 0, 7);
  return FALLBACK_COLORS[hash % FALLBACK_COLORS.length];
}

/** The most emoji (or letters) a circle has room for. */
export const GLYPHS_MAX = 3;

const graphemes = typeof Intl !== "undefined" && "Segmenter" in Intl ? new Intl.Segmenter(undefined, { granularity: "grapheme" }) : null;

/** The symbols of a text as a person counts them: a family, a flag or a thumb with a skin tone is one. */
export function symbolsOf(text: string): string[] {
  return graphemes ? Array.from(graphemes.segment(text), (s) => s.segment) : [...text];
}

/** What was typed as a picture, without spaces and cut to what fits. */
export function cleanGlyphs(text: string): string {
  return symbolsOf(text.replace(/\s+/g, "")).slice(0, GLYPHS_MAX).join("");
}

/** What sits in the circle: up to three emoji or letters, or the first letter of the name. */
export function kidGlyph(kid: Pick<Kid, "username" | "avatar">): string {
  const avatar = cleanGlyphs(kid.avatar ?? "");
  if (avatar) return avatar;
  return ([...kid.username.trim()][0] ?? "?").toUpperCase();
}
