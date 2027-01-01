import { describe, expect, it } from "vitest";
import { hexToHsl, hslToHex } from "./color";

describe("colour conversion", () => {
  it("reads hue, saturation and lightness", () => {
    expect(hexToHsl("#ff0000")).toEqual({ h: 0, s: 100, l: 50 });
    expect(hexToHsl("#0000ff")).toEqual({ h: 240, s: 100, l: 50 });
    expect(hexToHsl("#808080")).toEqual({ h: 0, s: 0, l: 50 });
    expect(hexToHsl("#ffffff").s).toBe(0);
  });
  it("writes #rrggbb", () => {
    expect(hslToHex({ h: 120, s: 100, l: 25 })).toBe("#008000");
    expect(hslToHex({ h: 0, s: 0, l: 0 })).toBe("#000000");
  });
});
