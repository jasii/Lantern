import { describe, expect, it } from "vitest";
import { DEFAULT_FILTERS } from "../app/route";
import { ageGroupsOf, availableAges, coverDownloadName, DEFAULT_ICON, emptyMessage, filterCards, inNoFamily, infoRows, normalizeLanguages, parseAge, progressInfo, resumePoint, ringDash, showRecentlyAdded, thumbOf, upNextLabel } from "./cards";
import type { Card } from "./types";

const card = (slug: string, extra: Partial<Card> = {}): Card => ({
  slug,
  archiveName: `${slug}.7z`,
  archiveSize: 1,
  downloadUrl: "",
  card: { Title: slug },
  tracks: [
    { num: 1, title: "Intro", duration: 100, audioUrl: "" },
    { num: 2, title: "Rocket", duration: 100, audioUrl: "" },
  ],
  ...extra,
});

describe("cards", () => {
  it("normalizes languages", () => {
    expect(normalizeLanguages("['en-US', 'Spanish', 'en']")).toEqual(["en", "es"]);
  });

  it("searches track titles and collections, and filters Up Next", () => {
    const all = [card("b"), card("a", { collections: ["Space"], inUpNext: true })];
    const slugs = (f: object) => filterCards(all, { ...DEFAULT_FILTERS, ...f }).map((c) => c.slug);
    expect(slugs({ query: "rocket" })).toEqual(["a", "b"]);
    expect(slugs({ query: "space" })).toEqual(["a"]);
    expect(slugs({ category: "up_next" })).toEqual(["a"]);
  });

  it("reads typed age ranges", () => {
    for (const raw of ["3-8", "3 – 8", "3—8", "3 to 8", "Ages 3-8", "3-8 years", "3-8 yrs", "3-8yrs.", "3-8 years old", "3 years to 8 years"]) expect(parseAge(raw)).toEqual({ min: 3, max: 8 });
    expect(parseAge("8+")).toEqual({ min: 8, max: Infinity });
    for (const raw of ["8 and up", "8 years and up", "8 years+", "8 and older"]) expect(parseAge(raw)).toEqual({ min: 8, max: Infinity });
    expect(parseAge("5")).toEqual({ min: 5, max: 5 });
    for (const raw of [undefined, "", "all ages", "8-3", "3-8-9", "toddlers", "years"]) expect(parseAge(raw)).toBeNull();
  });

  it("filters by the age groups a card overlaps", () => {
    const aged = (slug: string, AgeRange?: string) => card(slug, { card: { Title: slug, AgeRange } });
    const all = [aged("a", "2-5"), aged("b", "0-14"), aged("c"), aged("d", "all ages")];
    expect(ageGroupsOf(all[0])).toEqual(["0-2", "3-5"]);
    expect(ageGroupsOf(all[1])).toEqual(["0-2", "3-5", "6-8", "9+"]);
    expect(availableAges([all[0], all[2]])).toEqual(["0-2", "3-5"]);
    const slugs = (age: string) => filterCards(all, { ...DEFAULT_FILTERS, age }).map((c) => c.slug);
    expect(slugs("3-5")).toEqual(["a", "b"]);
    expect(slugs("9+")).toEqual(["b"]);
    expect(slugs("all")).toEqual(["a", "b", "c", "d"]);
  });

  it("resumes an unfinished card", () => {
    const started = card("a", { progress: { track_num: 2, position_sec: 50 } });
    expect(resumePoint(started)).toEqual({ index: 1, position: 50 });
    expect(progressInfo(started)).toEqual({ fraction: 0.75, left: 50 });
  });

  it("shows Recently added only above 8 cards", () => {
    expect(showRecentlyAdded(8)).toBe(false);
    expect(showRecentlyAdded(9)).toBe(true);
  });

  it("sizes the progress ring arc and clamps it", () => {
    const circ = 2 * Math.PI * 10;
    const [filled, gap] = ringDash(0.25, 10).split(" ").map(Number);
    expect(filled).toBeCloseTo(circ / 4, 1);
    expect(filled + gap).toBeCloseTo(circ, 1);
    expect(ringDash(2, 10).split(" ")[0]).toBe(circ.toFixed(2));
    expect(ringDash(NaN, 10).split(" ")[0]).toBe("0.00");
  });

  it("repeats the search in the empty message", () => {
    expect(emptyMessage("  rocket ")).toBe('No cards match "rocket".');
    expect(emptyMessage("")).toBe("No matching cards found.");
  });
});

describe("card info", () => {
  it("marks Card ID, Version and Size parent-only, and skips empty rows", () => {
    const rows = infoRows(card("a", { archiveSize: 2048, card: { Title: "a", Author: "Ann", Version: "2", CardID: "xyz" } }));
    const parentOnly = rows.filter((r) => r.parentOnly).map((r) => r.label);
    expect(parentOnly).toEqual(["Version", "Card ID", "Size"]);
    expect(rows.map((r) => r.label)).not.toContain("Collections");
    expect(rows.find((r) => r.label === "Author")?.parentOnly).toBe(false);
  });

  it("words the Up Next action by state", () => {
    expect(upNextLabel(card("a"))).toBe("Add to Up Next");
    expect(upNextLabel(card("a", { inUpNext: true }))).toBe("Remove from Up Next");
  });

  it("prefers thumbUrl for fast views and builds safe cover download filenames", () => {
    expect(thumbOf(card("a", { coverUrl: "/full.jpg", thumbUrl: "/thumb.webp" }))).toBe("/thumb.webp");
    expect(thumbOf(card("a", { coverUrl: "/full.jpg" }))).toBe("/full.jpg");
    expect(thumbOf(card("a"))).toBe(DEFAULT_ICON);
    expect(coverDownloadName(card("a", { card: { Title: "Hello: World?" } }))).toBe("Hello_ World_.jpg");
  });

  it("knows an adult with no family, but not a kid, a server admin or a member", () => {
    expect(inNoFamily({ role: "parent", household: null })).toBe(true);
    expect(inNoFamily({ role: "parent" })).toBe(true);
    expect(inNoFamily({ role: "parent", serverAdmin: true, household: null })).toBe(false);
    expect(inNoFamily({ role: "admin", household: null })).toBe(false);
    expect(inNoFamily({ role: "kid" })).toBe(false);
    expect(inNoFamily({ role: "parent", household: { id: "h", name: "Home", role: "owner" } })).toBe(false);
  });
});
