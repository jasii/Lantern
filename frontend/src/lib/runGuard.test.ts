import { describe, expect, it } from "vitest";
import { createRunGuard } from "./runGuard";

describe("run guard", () => {
  it("counts the latest run only", () => {
    const g = createRunGuard();
    const a = g.start();
    expect(g.isCurrent(a)).toBe(true);
    const b = g.start();
    expect(g.isCurrent(a)).toBe(false);
    expect(g.isCurrent(b)).toBe(true);
  });

  it("ignores a run after cancel", () => {
    const g = createRunGuard();
    const a = g.start();
    g.cancel();
    expect(g.isCurrent(a)).toBe(false);
  });

  it("starts fresh after cancel", () => {
    const g = createRunGuard();
    g.cancel();
    expect(g.isCurrent(g.start())).toBe(true);
  });
});
