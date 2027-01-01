import { afterEach, describe, expect, it, vi } from "vitest";
import bootSource from "../../themeBoot.js?raw";
import { categoryClass, parseChoice, resolveTheme, savedTheme, THEME_COLORS } from "./theme";

function stubStorage(value: string | null) {
  vi.stubGlobal("localStorage", { getItem: () => value, setItem: () => {} });
}

afterEach(() => vi.unstubAllGlobals());

describe("categoryClass", () => {
  it("gives common categories a fixed slot", () => {
    expect(categoryClass("story")).toBe("cat-0");
    expect(categoryClass("Music")).toBe("cat-5");
  });

  it("gives an unknown name a stable slot from 0 to 5", () => {
    const first = categoryClass("Dinosaurs");
    expect(categoryClass("Dinosaurs")).toBe(first);
    expect(first).toMatch(/^cat-[0-5]$/);
  });
});

describe("savedTheme", () => {
  it("restores a saved amoled theme", () => {
    stubStorage("amoled");
    expect(savedTheme()).toBe("amoled");
  });

  it("keeps a valid theme and falls back to light", () => {
    stubStorage("dark");
    expect(savedTheme()).toBe("dark");
    stubStorage("nonsense");
    expect(savedTheme()).toBe("light");
  });
});

describe("resolveTheme", () => {
  it("follows the device only on Match system", () => {
    expect(resolveTheme({ appearance: "system", darkStyle: "night" }, true)).toBe("night");
    expect(resolveTheme({ appearance: "system", darkStyle: "night" }, false)).toBe("light");
  });

  it("ignores the device for Light and Dark", () => {
    expect(resolveTheme({ appearance: "light", darkStyle: "amoled" }, true)).toBe("light");
    expect(resolveTheme({ appearance: "dark", darkStyle: "amoled" }, false)).toBe("amoled");
  });
});

describe("parseChoice", () => {
  it("defaults a new visitor to Match system with the Dark style", () => {
    expect(parseChoice(null, null, null)).toEqual({ appearance: "system", darkStyle: "dark" });
  });

  it("carries over every old single choice", () => {
    expect(parseChoice(null, null, "light")).toEqual({ appearance: "light", darkStyle: "dark" });
    expect(parseChoice(null, null, "dark")).toEqual({ appearance: "dark", darkStyle: "dark" });
    expect(parseChoice(null, null, "night")).toEqual({ appearance: "dark", darkStyle: "night" });
    expect(parseChoice(null, null, "amoled")).toEqual({ appearance: "dark", darkStyle: "amoled" });
  });

  it("prefers the new keys and ignores bad values", () => {
    expect(parseChoice("system", "night", "light")).toEqual({ appearance: "system", darkStyle: "night" });
    expect(parseChoice("nonsense", "nonsense", "nonsense")).toEqual({ appearance: "system", darkStyle: "dark" });
  });
});

describe("themeBoot.js", () => {
  const colors = { light: "#fff6e6", dark: "#141418", night: "#0e1433", amoled: "#000000" };

  /** Run the head script against a saved state and report what it set. */
  function boot(saved: Record<string, string>, systemDark: boolean) {
    let theme = "";
    let color = "";
    const meta = { setAttribute: (_: string, v: string) => (color = v) };
    new Function("window", "document", bootSource)(
      { localStorage: { getItem: (k: string) => saved[k] ?? null }, matchMedia: () => ({ matches: systemDark }) },
      { documentElement: { setAttribute: (_: string, v: string) => (theme = v) }, querySelector: () => meta },
    );
    return { theme, color };
  }

  it("agrees with resolveTheme for every saved state", () => {
    const appearances = [null, "system", "light", "dark", "junk"];
    const darkStyles = [null, "dark", "night", "amoled", "junk"];
    const legacies = [null, "light", "dark", "night", "amoled", "junk"];
    for (const a of appearances) for (const d of darkStyles) for (const l of legacies) for (const sys of [false, true]) {
      const saved: Record<string, string> = {};
      if (a) saved.lantern_appearance = a;
      if (d) saved.lantern_dark_style = d;
      if (l) saved.lantern_theme = l;
      const want = resolveTheme(parseChoice(a, d, l), sys);
      expect(boot(saved, sys)).toEqual({ theme: want, color: THEME_COLORS[want] });
    }
    expect(THEME_COLORS).toEqual(colors);
  });
});
