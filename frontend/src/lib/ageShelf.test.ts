import { describe, expect, it } from "vitest";
import { ageLine, ageOn, ageShelfCards, shelfSeed, shuffled } from "./cards";
import type { Card } from "./types";

const card = (slug: string, age?: string) => ({ slug, archiveName: slug, card: { AgeRange: age }, tracks: [] }) as unknown as Card;
const slugs = (list: Card[]) => list.map((c) => c.slug);
const day = (y: number, m: number, d: number) => new Date(y, m - 1, d, 23, 30);

describe("ageOn", () => {
  it("changes on the birthday, by the local date", () => {
    expect(ageOn("2020-05-10", day(2026, 5, 9))).toBe(5);
    expect(ageOn("2020-05-10", day(2026, 5, 10))).toBe(6);
    expect(ageOn("2020-05-10", day(2020, 12, 1))).toBe(0);
  });
  it("counts a 29 February birthday from 1 March", () => {
    expect(ageOn("2020-02-29", day(2025, 2, 28))).toBe(4);
    expect(ageOn("2020-02-29", day(2025, 3, 1))).toBe(5);
    expect(ageOn("2020-02-29", day(2028, 2, 29))).toBe(8);
  });
  it("is null for no, broken or future dates", () => {
    for (const bad of ["", "soon", "2021-02-30", "2027-01-01"]) expect(ageOn(bad, day(2026, 1, 1))).toBeNull();
  });
});

describe("ageLine", () => {
  it("counts the books that fit and the ones without an age", () => {
    expect(ageLine([card("a", "3-8"), card("b", "8+"), card("c"), card("d", "6")], 6, true)).toBe("Age 6: 2 books fit. 1 has no age and is hidden.");
    expect(ageLine([card("a", "1"), card("b"), card("c")], 1, true)).toBe("Age 1: 1 book fits. 2 have no age and are hidden.");
    expect(ageLine([card("b"), card("c")], 1, false)).toBe("Age 1: 0 books fit. 2 have no age and would be hidden.");
    expect(ageLine([], 4, true)).toBe("Age 4: 0 books fit.");
  });
});

describe("shuffled", () => {
  const cards = Array.from({ length: 30 }, (_, i) => card(`book-${i}`));

  it("depends on the seed and the slugs, not the order given", () => {
    const once = slugs(shuffled(cards, "one"));
    expect(slugs(shuffled([...cards].reverse(), "one"))).toEqual(once);
    expect(slugs(shuffled(cards, "two"))).not.toEqual(once);
    expect([...once].sort()).toEqual(slugs(cards).sort());
  });
  it("keeps the others in place when a card goes or comes", () => {
    const once = slugs(shuffled(cards, "one"));
    expect(slugs(shuffled(cards.slice(1), "one"))).toEqual(once.filter((s) => s !== "book-0"));
  });
  it("gives each child their own order", () => {
    const shelf = (childId: string) => slugs(ageShelfCards({ childId, name: "x", slugs: slugs(cards) }, cards, "one"));
    expect(shelf("a")).not.toEqual(shelf("b"));
  });
  it("has a new seed each day", () => {
    expect(shelfSeed(day(2026, 1, 1))).toBe(shelfSeed(new Date(2026, 0, 1, 0, 1)));
    expect(shelfSeed(day(2026, 1, 2))).not.toBe(shelfSeed(day(2026, 1, 1)));
  });
});
