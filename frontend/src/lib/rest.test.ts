import { describe, expect, it } from "vitest";
import { msUntilOpen, parseRest, restCopy, rulesSummary, whenOpens } from "./rest";

const local = (day: number, h: number, m = 0) => new Date(2026, 11, day, h, m);

describe("parseRest", () => {
  it("reads a rest body", () => {
    const until = local(20, 7).toISOString();
    expect(parseRest({ detail: "rest", reason: "quiet_hours", until })).toEqual({ reason: "quiet_hours", until });
  });
  it.each([null, undefined, {}, { reason: "other", until: "2026-12-20T07:00:00Z" }, { reason: "daily_limit", until: "nope" }])(
    "%j is not a rest",
    (data) => expect(parseRest(data)).toBeNull(),
  );
});

describe("whenOpens", () => {
  it("shows just the time later today", () => {
    expect(whenOpens(local(19, 18).toISOString(), local(19, 12), "en-US")).toBe("6:00 PM");
  });
  it("says tomorrow after midnight rolls over", () => {
    expect(whenOpens(local(20, 7).toISOString(), local(19, 22), "en-US")).toBe("tomorrow at 7:00 AM");
  });
  it("names the weekday when further away", () => {
    expect(whenOpens(local(22, 7).toISOString(), local(19, 22), "en-US")).toBe("Tuesday at 7:00 AM");
  });
});

describe("restCopy and msUntilOpen", () => {
  it("has a title per reason", () => {
    const now = local(19, 22);
    expect(restCopy({ reason: "quiet_hours", until: local(20, 7).toISOString() }, now, "en-US").title).toBe("Time to rest");
    expect(restCopy({ reason: "daily_limit", until: local(20, 0).toISOString() }, now, "en-US").message).toContain("tomorrow");
  });
  it("counts down and stops at zero", () => {
    const rest = { reason: "quiet_hours" as const, until: local(20, 7).toISOString() };
    expect(msUntilOpen(rest, local(20, 6, 59))).toBe(60_000);
    expect(msUntilOpen(rest, local(20, 8))).toBe(0);
  });
});

describe("rulesSummary", () => {
  it("lists only the rules that are set", () => {
    expect(rulesSummary({})).toEqual([]);
    expect(rulesSummary({ quiet_start: "19:30", quiet_end: "07:00", daily_limit_minutes: 45, require_approval: 1, age_filter: 1 })).toEqual([
      "Quiet 19:30 to 07:00",
      "45 min a day",
      "New cards need approval",
      "Books for their age",
    ]);
  });
});
