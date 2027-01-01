import { describe, expect, it } from "vitest";
import {
  addToList,
  expiresText,
  inviteTokenFromPath,
  inviteUrl,
  joinLimit,
  limitText,
  moveItem,
  navAccess,
  removeFromList,
  splitLimit,
  unnamedInvites,
  waitingForOwner,
} from "./households";

describe("daily limit", () => {
  it("splits minutes into hours and minutes", () => {
    expect(splitLimit(150)).toEqual({ hours: "2", minutes: "30" });
    expect(splitLimit(45)).toEqual({ hours: "0", minutes: "45" });
    expect(splitLimit(null)).toEqual({ hours: "", minutes: "" });
  });

  it("joins them back, with blanks and junk as zero", () => {
    expect(joinLimit("2", "30")).toBe(150);
    expect(joinLimit("", "45")).toBe(45);
    expect(joinLimit("1", "")).toBe(60);
    expect(joinLimit("", "")).toBeNull();
    expect(joinLimit("0", "0")).toBeNull();
    expect(joinLimit("abc", "-5")).toBeNull();
  });

  it("round-trips", () => {
    for (const m of [1, 59, 60, 61, 90, 1440]) {
      const { hours, minutes } = splitLimit(m);
      expect(joinLimit(hours, minutes)).toBe(m);
    }
  });

  it("describes the limit", () => {
    expect(limitText(150)).toBe("2 h 30 min a day");
    expect(limitText(60)).toBe("1 h a day");
    expect(limitText(45)).toBe("45 min a day");
    expect(limitText(null)).toBe("No daily limit");
  });
});

describe("shelf order", () => {
  it("moves an item up and down", () => {
    expect(moveItem(["a", "b", "c"], 2, 1)).toEqual(["a", "c", "b"]);
    expect(moveItem(["a", "b", "c"], 0, 1)).toEqual(["b", "a", "c"]);
  });

  it("clamps at the ends and ignores bad indexes", () => {
    expect(moveItem(["a", "b", "c"], 0, -1)).toEqual(["a", "b", "c"]);
    expect(moveItem(["a", "b", "c"], 2, 9)).toEqual(["a", "b", "c"]);
    expect(moveItem(["a", "b"], 5, 0)).toEqual(["a", "b"]);
  });

  it("does not change the original", () => {
    const list = ["a", "b"];
    moveItem(list, 0, 1);
    expect(list).toEqual(["a", "b"]);
  });

  it("adds once and removes", () => {
    expect(addToList(["a"], "b")).toEqual(["a", "b"]);
    expect(addToList(["a"], "a")).toEqual(["a"]);
    expect(removeFromList(["a", "b"], "a")).toEqual(["b"]);
  });
});

describe("invite links", () => {
  it("builds the link from the origin", () => {
    expect(inviteUrl("https://lantern.example", "abc_-1")).toBe("https://lantern.example/invite/abc_-1");
    expect(inviteUrl("https://lantern.example/", "t")).toBe("https://lantern.example/invite/t");
  });

  it("reads the token back from a path", () => {
    expect(inviteTokenFromPath("/invite/abc_-1")).toBe("abc_-1");
    expect(inviteTokenFromPath("/invite/abc/")).toBe("abc");
    expect(inviteTokenFromPath("/")).toBeNull();
    expect(inviteTokenFromPath("/invite/")).toBeNull();
    expect(inviteTokenFromPath("/invite/a/b")).toBeNull();
  });

  it("says when it expires", () => {
    const now = Date.UTC(2026, 0, 1);
    expect(expiresText(now / 1000 + 3 * 86400, now)).toBe("Expires in 3 days");
    expect(expiresText(now / 1000 + 3600, now)).toBe("Expires in 1 day");
    expect(expiresText(now / 1000 - 5, now)).toBe("Expires today");
  });
});

describe("navAccess", () => {
  const owner = { role: "parent" as const, serverAdmin: false, household: { id: "h", name: "H", role: "owner" as const } };
  const admin = { role: "admin" as const, serverAdmin: true, household: null };

  it("gives household adults Family and no Cards or Admin", () => {
    expect(navAccess(owner, true)).toEqual({ cards: false, admin: false, family: true });
  });

  it("gives the server admin Cards and Admin", () => {
    expect(navAccess(admin, true)).toEqual({ cards: true, admin: true, family: false });
  });

  it("gives a server admin who owns a household both", () => {
    expect(navAccess({ ...admin, household: owner.household }, true)).toEqual({ cards: true, admin: true, family: true });
  });

  it("gives children and a locked profile nothing", () => {
    expect(navAccess({ role: "kid", household: { id: "h", name: "H", role: "kid" } }, true)).toEqual({ cards: false, admin: false, family: false });
    expect(navAccess(owner, false)).toEqual({ cards: false, admin: false, family: false });
  });
});

describe("owner invites", () => {
  const list = [{ id: "a", householdName: "The Presets" }, { id: "b", householdName: null }, { id: "c" }];

  it("splits named links (waiting for an owner) from unnamed ones", () => {
    expect(waitingForOwner(list).map((i) => i.id)).toEqual(["a"]);
    expect(unnamedInvites(list).map((i) => i.id)).toEqual(["b", "c"]);
  });
});

