import { describe, expect, it } from "vitest";
import { categoryChoices, mergeSuggestions, pickBody, suggestStatus } from "./detailPicks";
import { langName, languageChoices } from "./languages";

const card = { slug: "a", title: "A", author: "", tracks: 1, duration: 1, category: "", language: "en" };

describe("missing card details", () => {
  it("saves only what was missing and is now picked", () => {
    expect(pickBody(card, undefined)).toBeNull();
    expect(pickBody(card, { category: "", language: "es" })).toBeNull();
    expect(pickBody(card, { category: "music", language: "es" })).toEqual({ category: "music" });
  });

  it("keeps the admin's own picks over the AI's", () => {
    const out = mergeSuggestions({ a: { category: "music" } }, [{ slug: "a", category: "stories", language: "en", reason: "why" }]);
    expect(out.a).toEqual({ category: "music", language: "en", reason: "why" });
  });

  it("never offers the placeholders as choices", () => {
    expect(categoryChoices(["stories", "uncategorized", "podcasts"])).toEqual(["activities", "music", "podcasts", "stories"]);
    expect(languageChoices(["en", "unknown", "nl"])).toContain("nl");
    expect(languageChoices(["unknown"])).not.toContain("unknown");
    expect(langName("nl")).toBe("NL");
  });

  it("says how many are left to ask about", () => {
    const s = { slug: "a", reason: "" };
    expect(suggestStatus({ suggestions: [s], asked: 2, total: 2 })).toBe("Filled in 1 of 2. Check them, then save.");
    expect(suggestStatus({ suggestions: [], asked: 40, total: 45 })).toContain("5 more");
  });
});
