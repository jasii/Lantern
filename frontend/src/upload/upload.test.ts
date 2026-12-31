import { describe as suite, expect, it } from "vitest";
import { describe, plainError } from "./upload";

suite("describe", () => {
  it("links an added card", () => {
    expect(describe({ filename: "a.7z", ok: true, title: "Bear", slug: "bear" })).toEqual({
      filename: "a.7z",
      status: "added",
      message: 'Added "Bear".',
      slug: "bear",
    });
  });

  it("explains a skipped card without IDs or file names", () => {
    const o = describe({ filename: "a.7z", ok: true, skipped: true, title: "Bear", matchedBy: "cardId", cardId: "xyz", existingArchive: "old.7z", slug: "bear" });
    expect(o.status).toBe("skipped");
    expect(o.message).toBe('Already in the library as "Bear".');
    expect(o.slug).toBe("bear");
  });

  it("has no link when the server gave no slug", () => {
    expect(describe({ filename: "a.7z", ok: true, title: "Bear", slug: null }).slug).toBeUndefined();
  });

  it("turns failures into plain language", () => {
    const o = describe({ filename: "a.7z", ok: false, error: "Invalid or corrupted .7z archive" });
    expect(o.status).toBe("failed");
    expect(o.message).toMatch(/damaged/);
  });
});

suite("plainError", () => {
  it("maps known errors", () => {
    expect(plainError("Network error")).toMatch(/reach Lantern/);
    expect(plainError("HTTP 500")).toMatch(/server had a problem/);
    expect(plainError("Only .7z archives are supported")).toMatch(/isn't a card file/);
  });
  it("falls back for empty and passes unknown text through", () => {
    expect(plainError("")).toBe("Something went wrong. Try again.");
    expect(plainError("Disk is full")).toBe("Disk is full");
  });
});
