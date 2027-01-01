import { describe, expect, it } from "vitest";
import { isSharedWith, pickedFirst, shareBody, shareSummary, withItem, type HouseholdShares } from "./sharing";

const house = (id: string, extra: Partial<HouseholdShares> = {}): HouseholdShares => ({
  id,
  name: id,
  autoNewCards: false,
  collections: [],
  cards: [],
  visibleCount: 0,
  ...extra,
});

describe("sharing helpers", () => {
  it("puts the picked ones first and keeps the order otherwise", () => {
    expect(pickedFirst(["a", "b", "c", "d"], (x) => x === "b" || x === "d")).toEqual(["b", "d", "a", "c"]);
  });
  it("tells a collection share from a card share", () => {
    const h = house("a", { collections: ["7"], cards: ["x"] });
    expect(isSharedWith(h, { kind: "collection", id: "7" })).toBe(true);
    expect(isSharedWith(h, { kind: "card", id: "7" })).toBe(false);
    expect(isSharedWith(h, { kind: "card", id: "x" })).toBe(true);
  });

  it("builds the request body for one target", () => {
    expect(shareBody(["a"], { kind: "card", id: "x" })).toEqual({ households: ["a"], collections: [], cards: ["x"] });
    expect(shareBody(["all"], { kind: "collection", id: "auto:Dinos" })).toEqual({
      households: ["all"],
      collections: ["auto:Dinos"],
      cards: [],
    });
  });

  it("adds and removes without duplicates", () => {
    expect(withItem(["a", "b"], "c", true)).toEqual(["a", "b", "c"]);
    expect(withItem(["a", "b"], "a", true)).toEqual(["b", "a"]);
    expect(withItem(["a", "b"], "a", false)).toEqual(["b"]);
  });

  it("summarises who has it", () => {
    const target = { kind: "card", id: "x" } as const;
    expect(shareSummary([], target)).toBe("There are no families yet.");
    expect(shareSummary([house("a"), house("b")], target)).toBe("Not shared with any family.");
    expect(shareSummary([house("a", { cards: ["x"] }), house("b")], target)).toBe("Shared with 1 of 2 families.");
    expect(shareSummary([house("a", { cards: ["x"] }), house("b", { cards: ["x"] })], target)).toBe("Shared with every family.");
  });
});
