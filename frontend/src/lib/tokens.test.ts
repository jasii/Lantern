import { describe, expect, it } from "vitest";
import { DEFAULT_EXPIRY, EXPIRY_OPTIONS, expiryText, scopeText } from "./tokens";

const now = Date.UTC(2026, 11, 21, 12);
const secs = (y: number, m: number, d: number) => Date.UTC(y, m - 1, d, 12) / 1000;

describe("expiryText", () => {
  it("says a token with no expiry never expires", () => {
    expect(expiryText(null, now)).toBe("Never expires");
    expect(expiryText(undefined, now)).toBe("Never expires");
  });
  it("names the date for a token still valid", () => {
    expect(expiryText(secs(2027, 3, 3), now)).toBe("Expires 3 Mar 2027");
  });
  it("says Expired once the time has passed", () => {
    expect(expiryText(secs(2026, 12, 1), now)).toBe("Expired");
  });
});

describe("scopeText", () => {
  it.each([
    ["full", "Everything"],
    ["mcp", "AI assistant only"],
    [undefined, "Everything"],
    ["something-new", "Everything"],
  ])("%s reads %s", (scope, text) => expect(scopeText(scope)).toBe(text));
});

describe("EXPIRY_OPTIONS", () => {
  it("defaults to 90 days and offers never", () => {
    expect(EXPIRY_OPTIONS.find((o) => o.key === DEFAULT_EXPIRY)?.days).toBe(90);
    expect(EXPIRY_OPTIONS.some((o) => o.days === null)).toBe(true);
  });
});
