import { describe, expect, it } from "vitest";
import { ListenRecorder } from "./recorder";

const make = (chunk = 60) => {
  let n = 0;
  return new ListenRecorder(() => `e${++n}`, chunk);
};

describe("ListenRecorder", () => {
  it("records a chunk when listening stops", () => {
    const r = make();
    expect(r.tick("a", 2, 5, true, 100)).toEqual([]);
    expect(r.tick("a", 2, 13, true, 108)).toEqual([]);
    const [e] = r.tick("a", 2, 13, false, 108);
    expect(e).toEqual({ id: "e1", slug: "a", track: 2, position: 13, seconds: 8, startedAt: 100, endedAt: 108 });
  });

  it("cuts a long listen into chunks", () => {
    const r = make(20);
    r.tick("a", 1, 0, true, 0);
    r.tick("a", 1, 10, true, 10);
    const out = r.tick("a", 1, 20, true, 20);
    expect(out).toHaveLength(1);
    expect(out[0].seconds).toBe(20);
  });

  it("closes at a track change and starts a new one", () => {
    const r = make();
    r.tick("a", 1, 0, true, 0);
    r.tick("a", 1, 10, true, 10);
    const out = r.tick("a", 2, 0, true, 10);
    expect(out).toHaveLength(1);
    expect(out[0]).toMatchObject({ track: 1, seconds: 10, endedAt: 10 });
    expect(r.openSpan()).toEqual({ startedAt: 10, seconds: 0 });
  });

  it("never counts more than a gap's worth of time for one tick", () => {
    const r = make(600);
    r.tick("a", 1, 0, true, 0);
    r.tick("a", 1, 1, true, 500); // the device slept
    expect(r.flush()?.seconds).toBe(20);
  });

  it("drops a chunk under a second and keeps events from overlapping in time", () => {
    const r = make();
    r.tick("a", 1, 0, true, 0);
    expect(r.tick("a", 1, 0, false, 0.4)).toEqual([]);
    r.tick("a", 1, 0, true, 50);
    const first = r.tick("a", 1, 9, true, 59);
    r.tick("a", 1, 9, false, 59);
    expect(first).toEqual([]);
  });
});
