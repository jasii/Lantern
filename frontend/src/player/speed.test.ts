import { describe, expect, it } from "vitest";
import { formatSpeed, PRESET_SPEEDS, snapSpeed } from "./speed";

describe("snapSpeed", () => {
  it("clamps to 0.5..2", () => {
    expect(snapSpeed(0.1)).toBe(0.5);
    expect(snapSpeed(5)).toBe(2);
  });
  it("rounds to 0.05", () => {
    expect(snapSpeed(1.34)).toBe(1.35);
    expect(snapSpeed(1.021)).toBe(1);
    expect(snapSpeed(0.7)).toBe(0.7);
  });
  it("keeps old saved values and presets unchanged", () => {
    for (const v of [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, ...PRESET_SPEEDS]) expect(snapSpeed(v)).toBe(v);
  });
  it("falls back to 1 for junk", () => {
    expect(snapSpeed(NaN)).toBe(1);
    expect(snapSpeed(Infinity)).toBe(1);
  });
});

describe("formatSpeed", () => {
  it("trims trailing zeros", () => {
    expect(formatSpeed(1.35)).toBe("1.35x");
    expect(formatSpeed(1)).toBe("1x");
    expect(formatSpeed(1.5)).toBe("1.5x");
  });
});
