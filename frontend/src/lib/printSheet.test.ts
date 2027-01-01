import { describe, expect, it } from "vitest";
import { addSlug, dropMissing, MAX_SHEET_CARDS, missingSlugs, pageCountFor, pageCountHeader, sheetBlocker, sheetBody, sheetProblem, sheetSummary, toggleSlug } from "./printSheet";

describe("selection", () => {
  it("adds in order, toggles off, and ignores repeats", () => {
    expect(toggleSlug(["a"], "b")).toEqual(["a", "b"]);
    expect(toggleSlug(["a", "b"], "a")).toEqual(["b"]);
    expect(addSlug(["a"], "a")).toEqual(["a"]);
  });
  it("stops at 90", () => {
    const full = Array.from({ length: MAX_SHEET_CARDS }, (_, i) => `c${i}`);
    expect(addSlug(full, "extra")).toHaveLength(MAX_SHEET_CARDS);
    expect(toggleSlug(full, "c0")).toHaveLength(MAX_SHEET_CARDS - 1);
  });
  it("drops cards that left the library", () => {
    expect(dropMissing(["a", "b", "c"], new Set(["a", "c"]))).toEqual(["a", "c"]);
  });
});

describe("summary", () => {
  it("counts pages of nine", () => {
    expect(pageCountFor(0)).toBe(0);
    expect(pageCountFor(9)).toBe(1);
    expect(pageCountFor(10)).toBe(2);
    expect(sheetSummary(10)).toBe("10 cards, 2 pages");
    expect(sheetSummary(1)).toBe("1 card, 1 page");
    expect(sheetSummary(0)).toBe("No cards picked");
    expect(sheetBlocker(0)).toBe("Pick at least one card");
    expect(sheetBlocker(2)).toBe("");
  });
  it("builds the request", () => {
    expect(sheetBody(["a"], "a4", false)).toEqual({ slugs: ["a"], paper: "a4", cropMarks: false });
  });
});

describe("errors", () => {
  it("names the missing cards", () => {
    expect(missingSlugs("Card not found: x, y")).toEqual(["x", "y"]);
    expect(sheetProblem(404, "Card not found: x, y")).toBe("These cards are no longer in the library: x, y. Remove them and try again.");
    expect(sheetProblem(404, "nope")).toMatch(/no longer in the library/);
  });
  it("states the limit on 422", () => {
    expect(sheetProblem(422)).toContain("90");
    expect(sheetProblem(500)).toBe("The sheet could not be made. Try again.");
  });
  it("reads the page count header", () => {
    expect(pageCountHeader("3")).toBe(3);
    expect(pageCountHeader(null)).toBeNull();
    expect(pageCountHeader("0")).toBeNull();
  });
});
