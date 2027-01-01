import { describe, expect, it } from "vitest";
import { canAddToShelf, childView, refusalMessage, shelfList, storyCard } from "./childView";
import type { Card } from "./types";

const card = (slug: string, extra: Partial<Card> = {}) =>
  ({ slug, archiveName: slug, card: { Title: slug }, tracks: [{ num: 1 }], ...extra }) as unknown as Card;

describe("childView", () => {
  it("gives adults and plain children the usual app", () => {
    expect(childView({ role: "parent" })).toEqual({ kind: "open" });
    expect(childView({ role: "admin", childRules: { storyLock: true, storyLockSlug: "a", curated: true } })).toEqual({ kind: "open" });
    expect(childView({ role: "kid", childRules: { storyLock: false, storyLockSlug: null, curated: false } })).toEqual({ kind: "open" });
    expect(childView({ role: "kid" })).toEqual({ kind: "open" });
  });

  it("gives a curated child the shelf", () => {
    expect(childView({ role: "kid", childRules: { storyLock: false, storyLockSlug: null, curated: true } })).toEqual({ kind: "shelf" });
  });

  it("lets the story lock win over the shelf", () => {
    expect(childView({ role: "kid", childRules: { storyLock: true, storyLockSlug: "tale", curated: true } })).toEqual({ kind: "story", slug: "tale" });
  });

  it("has no slug for a story lock that points nowhere", () => {
    expect(childView({ role: "kid", childRules: { storyLock: true, storyLockSlug: null, curated: false } })).toEqual({ kind: "story", slug: null });
  });
});

describe("shelfList", () => {
  it("keeps the parent's order for a curated shelf", () => {
    expect(shelfList([card("z"), card("a"), card("m", { tracks: [] })], true).map((c) => c.slug)).toEqual(["z", "a"]);
  });

  it("sorts the usual kid shelf", () => {
    expect(shelfList([card("z"), card("a")], false).map((c) => c.slug)).toEqual(["a", "z"]);
  });
});

describe("storyCard", () => {
  it("finds the locked book", () => {
    expect(storyCard([card("a"), card("b")], "b")?.slug).toBe("b");
  });
  it("is null when the book is missing, empty or unset", () => {
    expect(storyCard([card("a")], "b")).toBeNull();
    expect(storyCard([card("a", { tracks: [] })], "a")).toBeNull();
    expect(storyCard([card("a")], null)).toBeNull();
  });
});

describe("refusalMessage", () => {
  it("knows the two book refusals", () => {
    expect(refusalMessage("Locked to one audiobook")).toMatch(/one story/);
    expect(refusalMessage("Not on your shelf")).toMatch(/shelf/);
  });
  it("ignores anything else", () => {
    expect(refusalMessage("Parent lock is on")).toBeNull();
    expect(refusalMessage(undefined)).toBeNull();
  });
});

describe("canAddToShelf", () => {
  it("only offers books that are known to be off the shelf", () => {
    expect(canAddToShelf(card("a", { onShelf: false }))).toBe(true);
    expect(canAddToShelf(card("a", { onShelf: true }))).toBe(false);
    expect(canAddToShelf(card("a"))).toBe(false);
  });
});
