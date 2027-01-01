import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type { HouseholdSharing } from "../lib/sharing";
import { SharingForm } from "./SharingPage";

const sharing: HouseholdSharing = {
  id: "h1",
  name: "The Oaks",
  autoNewCards: true,
  addCards: "ask",
  collections: ["space"],
  cards: ["a", "b"],
  visibleCount: 3,
  choices: {
    collections: [{ key: "animals", name: "Animals", count: 4 }, { key: "space", name: "Space", count: 1 }],
    library: [{ slug: "a", title: "A", author: "" }],
  },
};

describe("SharingForm", () => {
  const html = renderToStaticMarkup(<SharingForm sharing={sharing} onClose={() => {}} onSaved={() => {}} />);

  it("starts from what the family has now", () => {
    expect(html).toContain("Cards for The Oaks");
    expect(html).toContain("Collections (1)");
    expect(html).toContain("Single cards (2)");
    expect(html).toMatch(/aria-pressed="true"[^>]*>Needs approval/);
  });

  it("lists the shared collections first", () => {
    expect(html.indexOf('title="Space"')).toBeLessThan(html.indexOf('title="Animals"'));
  });
});
