import { describe, expect, it } from "vitest";
import { addableCards, pageOf } from "./moreBooks";
import type { Card } from "./types";

const card = (slug: string, tracks = 1) => ({ slug, tracks: Array.from({ length: tracks }, (_, i) => ({ num: i + 1 })) }) as unknown as Card;

describe("addableCards", () => {
  it("drops cards with no tracks", () => {
    expect(addableCards([card("a"), card("b", 0)]).map((c) => c.slug)).toEqual(["a"]);
  });
});

describe("pageOf", () => {
  const list = Array.from({ length: 50 }, (_, i) => i);

  it("slices a page of 24", () => {
    const p = pageOf(list, 2);
    expect(p.items[0]).toBe(24);
    expect(p.items).toHaveLength(24);
    expect(p.pages).toBe(3);
  });

  it("keeps a short last page", () => {
    expect(pageOf(list, 3).items).toHaveLength(2);
  });

  it("clamps a page past the end or below 1", () => {
    expect(pageOf(list, 9).page).toBe(3);
    expect(pageOf(list, 0).page).toBe(1);
  });

  it("has one empty page for an empty list", () => {
    expect(pageOf([], 4)).toEqual({ items: [], page: 1, pages: 1 });
  });
});
