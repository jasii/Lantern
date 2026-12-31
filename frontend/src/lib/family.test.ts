import { describe, expect, it } from "vitest";
import { cleanGlyphs, isHexColor, kidColor, kidGlyph } from "./family";

describe("kidColor", () => {
  it("uses the chosen colour", () => {
    expect(kidColor({ username: "Mia", color: "#ff7a00" })).toBe("#ff7a00");
  });
  it("falls back to a steady colour per name", () => {
    const a = kidColor({ username: "Mia", color: null });
    expect(kidColor({ username: "mia" })).toBe(a);
    expect(a).toMatch(/^#[0-9a-f]{6}$/);
  });
  it("ignores an invalid colour", () => {
    expect(kidColor({ username: "Mia", color: "red" })).toMatch(/^#[0-9a-f]{6}$/);
  });
});

describe("kidGlyph", () => {
  it("prefers the avatar", () => {
    expect(kidGlyph({ username: "Mia", avatar: " 🦊 " })).toBe("🦊");
  });
  it("uses the first letter otherwise", () => {
    expect(kidGlyph({ username: "mia", avatar: "" })).toBe("M");
  });
});

describe("cleanGlyphs", () => {
  it("keeps three emoji, however many characters each is made of", () => {
    expect(cleanGlyphs("🦊🐻🐼🐸")).toBe("🦊🐻🐼");
    expect(cleanGlyphs("👨‍👩‍👧‍👦👍🏽🇫🇷🚀")).toBe("👨‍👩‍👧‍👦👍🏽🇫🇷");
  });
  it("drops spaces and cuts a word saved before the limit", () => {
    expect(cleanGlyphs(" 🦊 🐻 ")).toBe("🦊🐻");
    expect(kidGlyph({ username: "Mia", avatar: "Avatar" })).toBe("Ava");
  });
});

describe("isHexColor", () => {
  it("accepts only #rrggbb", () => {
    expect(isHexColor("#7c3aed")).toBe(true);
    expect(isHexColor("#fff")).toBe(false);
  });
});
