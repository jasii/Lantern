import { describe, expect, it } from "vitest";
import { batches, canSaveOffline, dayStartAt, inQuietWindow, offlineCardAllowed, offlineShelf, offlineVerdict, parseHhmm, reconcile, remainingNow } from "./rules";
import type { OfflineRules } from "./types";

// 2026-12-20 12:00:00 UTC; the server is at UTC-5, so its local day began at 05:00 UTC.
const NOON = Date.UTC(2026, 11, 20, 12, 0, 0) / 1000;
const MIDNIGHT = Date.UTC(2026, 11, 20, 5, 0, 0) / 1000;

const rules = (over: Partial<OfflineRules> = {}): OfflineRules => ({
  restricted: true,
  dailyLimitMinutes: null,
  quietStart: null,
  quietEnd: null,
  storyLock: false,
  storyLockSlug: null,
  curated: false,
  remainingTodaySeconds: null,
  listenedTodaySeconds: 0,
  serverTime: NOON,
  utcOffsetMinutes: -300,
  todayStartsAt: MIDNIGHT,
  ...over,
});

describe("quiet hours", () => {
  it("parses times and handles windows across midnight", () => {
    expect(parseHhmm("07:30")).toBe(450);
    expect(parseHhmm("7:05")).toBe(425);
    expect(parseHhmm("25:00")).toBeNull();
    expect(parseHhmm(null)).toBeNull();
    expect(inQuietWindow(60, 20 * 60, 7 * 60)).toBe(true);
    expect(inQuietWindow(12 * 60, 20 * 60, 7 * 60)).toBe(false);
    expect(inQuietWindow(60, 60, 60)).toBe(false);
  });

  it("rests a child during quiet hours and says when it opens", () => {
    const r = rules({ quietStart: "20:00", quietEnd: "07:00" });
    // 23:00 server time = 04:00 UTC the next day
    const now = Date.UTC(2026, 11, 21, 4, 0, 0) / 1000;
    const v = offlineVerdict(r, now + 1000, false, now, []);
    expect(v.kind).toBe("resting");
    if (v.kind === "resting") {
      expect(v.reason).toBe("quiet_hours");
      // 07:00 server time = 12:00 UTC
      expect(v.until.getTime() / 1000).toBe(Date.UTC(2026, 11, 21, 12, 0, 0) / 1000);
    }
  });

  it("opens again after the window", () => {
    const r = rules({ quietStart: "20:00", quietEnd: "07:00" });
    expect(offlineVerdict(r, NOON + 1000, false, NOON, []).kind).toBe("allowed");
  });
});

describe("daily limit", () => {
  const r = rules({ dailyLimitMinutes: 30, remainingTodaySeconds: 600, serverTime: NOON });

  it("subtracts listening since the manifest", () => {
    expect(remainingNow(r, NOON + 100, [{ startedAt: NOON + 10, seconds: 200 }])).toBe(400);
    // listening before the manifest is already in remainingTodaySeconds
    expect(remainingNow(r, NOON + 100, [{ startedAt: NOON - 500, seconds: 200 }])).toBe(600);
  });

  it("rests until the next local midnight when used up", () => {
    const v = offlineVerdict(r, NOON + 99999, false, NOON + 100, [{ startedAt: NOON + 1, seconds: 700 }]);
    expect(v.kind).toBe("resting");
    if (v.kind === "resting") {
      expect(v.reason).toBe("daily_limit");
      expect(v.until.getTime() / 1000).toBe(MIDNIGHT + 86400);
    }
  });

  it("starts over on the next day", () => {
    const tomorrow = MIDNIGHT + 86400 + 3600;
    expect(dayStartAt(r, tomorrow)).toBe(MIDNIGHT + 86400);
    expect(remainingNow(r, tomorrow, [{ startedAt: NOON + 1, seconds: 700 }])).toBe(1800);
    expect(remainingNow(r, tomorrow, [{ startedAt: MIDNIGHT + 86400 + 60, seconds: 100 }])).toBe(1700);
  });

  it("has no limit when none is set", () => {
    expect(remainingNow(rules(), NOON, [])).toBeNull();
  });
});

describe("who is held back", () => {
  it("never holds back an adult", () => {
    const r = rules({ quietStart: "00:00", quietEnd: "23:59" });
    expect(offlineVerdict(r, 0, true, NOON, []).kind).toBe("allowed");
  });

  it("blocks a child once the manifest has expired", () => {
    expect(offlineVerdict(rules(), NOON - 1, false, NOON, []).kind).toBe("expired");
    expect(offlineVerdict(rules(), NOON + 1, false, NOON, []).kind).toBe("allowed");
  });

  it("lets an unrestricted child listen", () => {
    expect(offlineVerdict(rules({ restricted: false, quietStart: "00:00", quietEnd: "23:59" }), NOON + 1, false, NOON, []).kind).toBe("allowed");
  });
});

describe("story lock and the shelf", () => {
  const locked = rules({ storyLock: true, storyLockSlug: "b" });
  it("allows only the locked book to a child", () => {
    expect(offlineCardAllowed(locked, "b", false)).toBe(true);
    expect(offlineCardAllowed(locked, "a", false)).toBe(false);
    expect(offlineCardAllowed(locked, "a", true)).toBe(true);
    expect(offlineShelf([{ slug: "a" }, { slug: "b" }], locked, false)).toEqual([{ slug: "b" }]);
    expect(offlineShelf([{ slug: "a" }, { slug: "b" }], locked, true)).toHaveLength(2);
  });
});

describe("save for offline", () => {
  it("follows the manifest for a child", () => {
    expect(canSaveOffline(false, "off", new Set(["a"]), "a")).toBe(false);
    expect(canSaveOffline(false, "picked", new Set(["a"]), "a")).toBe(true);
    expect(canSaveOffline(false, "picked", new Set(["a"]), "b")).toBe(false);
    expect(canSaveOffline(false, "all", null, "a")).toBe(false);
    expect(canSaveOffline(false, "all", new Set(["a"]), "a", rules({ storyLock: true, storyLockSlug: "z" }))).toBe(false);
  });
  it("is open to an adult", () => {
    expect(canSaveOffline(true, undefined, null, "a")).toBe(true);
  });
});

describe("reconcile", () => {
  it("removes cards the server dropped and refetches changed ones", () => {
    const plan = reconcile({ a: "1", b: "1", c: "1" }, { a: "1", b: "2", d: "1" });
    expect(plan.remove.sort()).toEqual(["b", "c"]);
    expect(plan.redownload).toEqual(["b"]);
  });
  it("leaves matching cards alone", () => {
    expect(reconcile({ a: "1" }, { a: "1" })).toEqual({ remove: [], redownload: [] });
  });
});

describe("sync batches", () => {
  it("sends at most 500 events a request", () => {
    const events = Array.from({ length: 1201 }, (_, i) => i);
    expect(batches(events).map((b) => b.length)).toEqual([500, 500, 201]);
    expect(batches([])).toEqual([]);
  });
});
