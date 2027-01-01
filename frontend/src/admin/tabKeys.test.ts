import { describe, expect, it } from "vitest";
import { nextTab } from "./tabKeys";

describe("nextTab", () => {
  it("wraps with the arrow keys", () => {
    expect(nextTab("ArrowRight", 5, 6)).toBe(0);
    expect(nextTab("ArrowLeft", 0, 6)).toBe(5);
    expect(nextTab("ArrowRight", 1, 6)).toBe(2);
  });
  it("jumps with Home and End", () => {
    expect(nextTab("Home", 3, 6)).toBe(0);
    expect(nextTab("End", 3, 6)).toBe(5);
  });
  it("ignores other keys", () => {
    expect(nextTab("a", 1, 6)).toBeNull();
    expect(nextTab("ArrowRight", 0, 0)).toBeNull();
  });
});
