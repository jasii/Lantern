import { describe, expect, it } from "vitest";
import { scopeOf } from "./scope";

describe("scopeOf", () => {
  it("keeps one account's households apart", () => {
    const a = scopeOf({ id: "u1", household: { id: "h1", name: "A", role: "parent" } });
    const b = scopeOf({ id: "u1", household: { id: "h2", name: "B", role: "parent" } });
    expect(a).not.toBe(b);
    expect(a).toBe("u1:h1");
  });
  it("has a scope without a household", () => {
    expect(scopeOf({ id: "u1" })).toBe("u1:none");
    expect(scopeOf({ id: "u1", household: null })).toBe("u1:none");
  });
});
