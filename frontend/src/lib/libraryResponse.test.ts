import { describe, expect, it } from "vitest";
import { collectionCover, collectionThumb, parseLibrary } from "./libraryResponse";
import type { Card } from "./types";

const card = (coverUrl?: string, thumbUrl?: string) =>
  ({ slug: "a", archiveName: "", archiveSize: 0, downloadUrl: "", tracks: [], coverUrl, thumbUrl }) as Card;

describe("library response", () => {
  it("reads cards and collection covers", () => {
    const out = parseLibrary({
      cards: [card()],
      collectionCovers: { Bedtime: "/art/b.png", Bad: 5, Empty: "" },
      collectionThumbCovers: { Bedtime: "/api/thumbnails/collections/1?v=abc" },
    });
    expect(out.cards).toHaveLength(1);
    expect(out.collectionCovers).toEqual({ Bedtime: "/art/b.png" });
    expect(out.collectionThumbCovers).toEqual({ Bedtime: "/api/thumbnails/collections/1?v=abc" });
  });

  it("copes with an older shape or junk", () => {
    expect(parseLibrary({ cards: [card()] }).collectionCovers).toEqual({});
    expect(parseLibrary({ cards: [card()] }).collectionThumbCovers).toEqual({});
    expect(parseLibrary(null)).toEqual({ cards: [], collectionCovers: {}, collectionThumbCovers: {}, ageShelves: [] });
    expect(parseLibrary({ cards: "x", collectionCovers: [] }).cards).toEqual([]);
  });

  it("reads age shelves and drops broken entries", () => {
    const out = parseLibrary({ ageShelves: [{ childId: "k", name: "Emma", slugs: ["a", 3, "b"] }, null, { childId: "x" }] });
    expect(out.ageShelves).toEqual([{ childId: "k", name: "Emma", slugs: ["a", "b"] }]);
    expect(parseLibrary({ cards: [], ageShelves: "no" }).ageShelves).toEqual([]);
  });

  it("prefers a collection's own art over the first card", () => {
    expect(collectionCover("A", { A: "/own.png" }, [card("/first.png")])).toBe("/own.png");
    expect(collectionCover("B", { A: "/own.png" }, [card("/first.png")])).toBe("/first.png");
    expect(collectionCover("B", {}, [card()])).toBeUndefined();
    expect(collectionThumb("A", { A: "/t.webp" }, { A: "/own.png" }, [card("/first.png", "/first-t.webp")])).toBe("/t.webp");
    expect(collectionThumb("B", { A: "/t.webp" }, { A: "/own.png" }, [card("/first.png", "/first-t.webp")])).toBe("/first-t.webp");
  });
});
