import { describe, expect, it } from "vitest";
import { comboItems, comboLabel, mergeOptions, moveActive } from "./combobox";

describe("mergeOptions", () => {
  it("drops blanks and case-insensitive duplicates, keeping the first spelling", () => {
    expect(mergeOptions(["Stories", " "], ["stories", "Music"], undefined)).toEqual(["Stories", "Music"]);
  });
});

describe("comboItems", () => {
  const options = ["Bedtime", "Stories", "Songs of the sea"];

  it("lists everything for an empty query, with no Add row", () => {
    expect(comboItems(options, "")).toEqual(options.map((value) => ({ kind: "option", value })));
  });

  it("filters by contained text, starts-with first", () => {
    const values = comboItems(["Tales", "Stories", "Bedtime", "Songs"], "s").filter((i) => i.kind === "option").map((i) => i.value);
    expect(values).toEqual(["Stories", "Songs", "Tales"]);
  });

  it("offers Add for a new value but not for an exact match in any case", () => {
    expect(comboItems(options, "Poems").at(-1)).toEqual({ kind: "new", value: "Poems" });
    expect(comboItems(options, "stories").some((i) => i.kind === "new")).toBe(false);
  });

  it("labels the Add row with the typed text", () => {
    expect(comboLabel({ kind: "new", value: "Poems" })).toBe('Add "Poems"');
    expect(comboLabel({ kind: "option", value: "Music" })).toBe("Music");
  });
});

describe("moveActive", () => {
  it("wraps around and starts at the ends", () => {
    expect(moveActive(-1, 1, 3)).toBe(0);
    expect(moveActive(-1, -1, 3)).toBe(2);
    expect(moveActive(2, 1, 3)).toBe(0);
    expect(moveActive(0, -1, 3)).toBe(2);
    expect(moveActive(0, 1, 0)).toBe(-1);
  });
});
