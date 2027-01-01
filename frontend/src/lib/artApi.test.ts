import { describe, expect, it } from "vitest";
import { artProblem } from "./artApi";

describe("art file check", () => {
  it("accepts PNG, JPEG and WebP", () => {
    for (const type of ["image/png", "image/jpeg", "image/webp"]) expect(artProblem({ type, size: 1000 })).toBe("");
  });
  it("refuses other types and big files", () => {
    expect(artProblem({ type: "image/gif", size: 1 })).toMatch(/PNG/);
    expect(artProblem({ type: "image/png", size: 11 * 1024 * 1024 })).toMatch(/10 MB/);
  });
});
