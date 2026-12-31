import { describe, expect, it } from "vitest";
import { applyPreset, FLAG_KEYS, PRESETS, resolveLayout, toggleFlag } from "./playerLayout";

describe("presets", () => {
  it("standard has everything on", () => {
    expect(Object.values(PRESETS.standard).every(Boolean)).toBe(true);
  });

  it("mirrors the server for driving", () => {
    expect(PRESETS.driving).toEqual({
      showScrubber: false,
      canSeek: false,
      showPrevNext: true,
      showVolume: false,
      showSpeed: false,
      showRepeat: false,
      showSleep: false,
      showTrackList: false,
      showTrackIcon: false,
    });
  });

  it("mirrors the server for simple and bedtime", () => {
    expect(PRESETS.simple).toMatchObject({ showScrubber: true, canSeek: false, showPrevNext: true, showVolume: false, showSpeed: false, showRepeat: false, showSleep: false, showTrackList: false, showTrackIcon: true });
    expect(PRESETS.bedtime).toMatchObject({ showScrubber: true, canSeek: false, showPrevNext: false, showVolume: false, showSpeed: false, showRepeat: false, showSleep: true, showTrackList: false, showTrackIcon: true });
  });

  it("puts repeat after speed", () => {
    expect(FLAG_KEYS.indexOf("showRepeat")).toBe(FLAG_KEYS.indexOf("showSpeed") + 1);
  });

  it("covers every flag in every preset", () => {
    for (const flags of Object.values(PRESETS)) expect(Object.keys(flags).sort()).toEqual([...FLAG_KEYS].sort());
  });
});

describe("resolveLayout", () => {
  it("falls back to standard for nothing or junk", () => {
    expect(resolveLayout(undefined).preset).toBe("standard");
    expect(resolveLayout({ preset: "nope" }).showVolume).toBe(true);
  });

  it("applies overrides over the preset and ignores non-booleans", () => {
    const layout = resolveLayout({ preset: "simple", showVolume: true, showSpeed: "yes" });
    expect(layout.showVolume).toBe(true);
    expect(layout.showSpeed).toBe(false);
  });
});

describe("editing", () => {
  it("choosing a preset fills its flags", () => {
    expect(applyPreset("bedtime")).toEqual({ preset: "bedtime", ...PRESETS.bedtime });
  });

  it("toggling a flag switches to custom", () => {
    const next = toggleFlag(applyPreset("simple"), "showVolume");
    expect(next.preset).toBe("custom");
    expect(next.showVolume).toBe(true);
    expect(next.showSleep).toBe(false);
  });
});
