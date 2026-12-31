/** The four looks the stylesheet has: `[data-theme="..."]`. */
export const THEMES = ["light", "dark", "night", "amoled"] as const;
export type Theme = (typeof THEMES)[number];

export const THEME_NAMES: Record<Theme, string> = { light: "Light", dark: "Dark", night: "Night", amoled: "AMOLED" };

/** What a person picks: follow the device, or always light, or always dark. */
export const APPEARANCES = ["system", "light", "dark"] as const;
export type Appearance = (typeof APPEARANCES)[number];
export const APPEARANCE_NAMES: Record<Appearance, string> = { system: "Match system", light: "Light", dark: "Dark" };

/** Which dark look is used whenever the app is dark. */
export const DARK_STYLES = ["dark", "night", "amoled"] as const;
export type DarkStyle = (typeof DARK_STYLES)[number];

/** The colour behind the browser's own bar (the theme-color meta tag); keep in step with `--bg` in styles.css. */
export const THEME_COLORS: Record<Theme, string> = { light: "#fff6e6", dark: "#141418", night: "#0e1433", amoled: "#000000" };

const APPEARANCE_KEY = "lantern_appearance";
const DARK_STYLE_KEY = "lantern_dark_style";
/** The single choice saved before there was a separate appearance: light, dark, night or amoled. */
const LEGACY_KEY = "lantern_theme";

export interface ThemeChoice {
  appearance: Appearance;
  darkStyle: DarkStyle;
}

/** The look for a choice. `systemDark` is the device's `prefers-color-scheme: dark`. */
export function resolveTheme({ appearance, darkStyle }: ThemeChoice, systemDark: boolean): Theme {
  if (appearance === "light") return "light";
  if (appearance === "dark" || systemDark) return darkStyle;
  return "light";
}

/** Read a saved choice. Anything saved before the split carries over (Night stays dark with the Night style); a new visitor matches the system. */
export function parseChoice(appearance: string | null, darkStyle: string | null, legacy: string | null): ThemeChoice {
  const style = DARK_STYLES.includes(darkStyle as DarkStyle) ? (darkStyle as DarkStyle) : null;
  if (APPEARANCES.includes(appearance as Appearance)) return { appearance: appearance as Appearance, darkStyle: style ?? "dark" };
  if (legacy === "light") return { appearance: "light", darkStyle: style ?? "dark" };
  if (legacy === "dark" || legacy === "night" || legacy === "amoled") return { appearance: "dark", darkStyle: style ?? legacy };
  return { appearance: "system", darkStyle: style ?? "dark" };
}

export function savedChoice(): ThemeChoice {
  try {
    return parseChoice(localStorage.getItem(APPEARANCE_KEY), localStorage.getItem(DARK_STYLE_KEY), localStorage.getItem(LEGACY_KEY));
  } catch {
    return parseChoice(null, null, null);
  }
}

function systemDark(): boolean {
  return typeof matchMedia === "function" && matchMedia("(prefers-color-scheme: dark)").matches;
}

/** The look the saved choice gives right now. */
export function savedTheme(): Theme {
  return resolveTheme(savedChoice(), systemDark());
}

// While the sleep timer dims the app to Night, a change of the device's scheme must not undo it.
let previewing = false;

function show(theme: Theme) {
  document.documentElement.setAttribute("data-theme", theme);
  let meta = document.querySelector<HTMLMetaElement>('meta[name="theme-color"]');
  if (!meta) {
    meta = document.createElement("meta");
    meta.name = "theme-color";
    document.head.appendChild(meta);
  }
  meta.content = THEME_COLORS[theme];
}

export function applyChoice(choice: ThemeChoice) {
  localStorage.setItem(APPEARANCE_KEY, choice.appearance);
  localStorage.setItem(DARK_STYLE_KEY, choice.darkStyle);
  previewing = false;
  show(resolveTheme(choice, systemDark()));
}

/** Show the saved choice, and keep following the device while the choice is "Match system". Returns a stop function. */
export function startTheme(): () => void {
  show(savedTheme());
  if (typeof matchMedia !== "function") return () => {};
  const query = matchMedia("(prefers-color-scheme: dark)");
  const onChange = () => {
    if (!previewing) show(savedTheme());
  };
  query.addEventListener("change", onChange);
  return () => query.removeEventListener("change", onChange);
}

/** Show a theme without saving it, so a reload or the end of a sleep timer brings the saved one back. */
export function previewTheme(theme: Theme) {
  previewing = theme !== savedTheme();
  show(theme);
}

// Every category gets one of six colours (see .cat-0 to .cat-5 in styles.css).
// Common names have a fixed slot; any other name gets a steady one from its letters.
const CATEGORY_SLOTS: Record<string, number> = {
  all: 3, up_next: 1, collections: 4, story: 0, stories: 0, music: 5, radio: 3, podcast: 3, activities: 2, activity: 2, education: 1, sleep: 4,
};

export function categoryClass(name: string): string {
  const key = name.trim().toLowerCase();
  const slot = CATEGORY_SLOTS[key] ?? [...key].reduce((h, c) => (h * 31 + c.codePointAt(0)!) >>> 0, 7) % 6;
  return `cat-${slot}`;
}
