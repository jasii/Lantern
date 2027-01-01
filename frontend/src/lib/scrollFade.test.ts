import { describe, expect, it } from "vitest";
import { fadeSides } from "./scrollFade";

describe("fadeSides", () => {
  it("fades only the right edge at the start", () => {
    expect(fadeSides(0, 300, 600)).toEqual({ start: false, end: true });
  });
  it("fades both edges in the middle", () => {
    expect(fadeSides(100, 300, 600)).toEqual({ start: true, end: true });
  });
  it("fades only the left edge at the end", () => {
    expect(fadeSides(300, 300, 600)).toEqual({ start: true, end: false });
  });
  it("fades nothing when everything fits", () => {
    expect(fadeSides(0, 300, 300)).toEqual({ start: false, end: false });
  });
});
