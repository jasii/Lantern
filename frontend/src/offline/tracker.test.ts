import { beforeEach, describe, expect, it, vi } from "vitest";

const put = vi.fn();
vi.mock("./idb", () => ({
  idbPut: (...a: unknown[]) => put(...a),
  idbDelete: () => Promise.resolve(),
  idbList: () => Promise.resolve([]),
}));

import { OfflineTracker } from "./tracker";

const listen = (t: OfflineTracker, from: number) => {
  t.tick("a", 1, 0, true, 60, from);
  t.tick("a", 1, 10, true, 60, from + 10);
  t.tick("a", 1, 10, false, 60, from + 10);
};
const settle = () => new Promise((r) => setTimeout(r, 0));

describe("OfflineTracker storage", () => {
  beforeEach(() => put.mockReset());

  it("keeps events in memory when storage fails, warns once, and retries", async () => {
    put.mockRejectedValue(new Error("quota"));
    const t = new OfflineTracker("u:h", true);
    const warn = vi.fn();
    t.onStorageError = warn;
    listen(t, 100);
    listen(t, 200);
    await settle();
    expect(warn).toHaveBeenCalledTimes(1);
    expect(t.pending()).toHaveLength(2);
    await settle();
    put.mockResolvedValue(undefined);
    put.mockClear();
    t.pending();
    await settle();
    expect(put).toHaveBeenCalledTimes(2); // both tried again
    put.mockClear();
    t.pending();
    await settle();
    expect(put).not.toHaveBeenCalled(); // stored now, nothing left to retry
  });
});
