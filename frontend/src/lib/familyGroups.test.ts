import { describe, expect, it } from "vitest";
import { familyOf, groupByFamily, roleInFamily } from "./familyGroups";
import type { HouseholdRef } from "./types";

const account = (id: string, role: string, ...families: [string, HouseholdRef["role"]][]) => ({
  id,
  role,
  households: families.map(([fid, r]) => ({ id: fid, name: fid, role: r })),
});
const families = [{ id: "h1" }, { id: "h2" }];
const ann = account("ann", "admin", ["h1", "owner"]);
const bob = account("bob", "parent", ["h1", "parent"], ["h2", "owner"]);
const kid = account("kid", "kid", ["h1", "kid"]);
const loner = account("loner", "parent");
const stale = account("stale", "parent", ["gone", "parent"]);

describe("groupByFamily", () => {
  const ids = (groups: ReturnType<typeof groupByFamily<{ id: string }, typeof ann>>) => groups.map((g) => [g.family?.id ?? null, g.accounts.map((a) => a.id)]);

  it("lists each family's accounts in order, and the rest last", () => {
    expect(ids(groupByFamily(families, [kid, bob, loner, ann, stale]))).toEqual([
      ["h1", ["kid", "bob", "ann"]],
      ["h2", ["bob"]],
      [null, ["loner", "stale"]],
    ]);
  });

  it("keeps empty families and leaves out an empty rest", () => {
    expect(ids(groupByFamily(families, [ann]))).toEqual([["h1", ["ann"]], ["h2", []]]);
    expect(ids(groupByFamily([], [loner]))).toEqual([[null, ["loner"]]]);
  });
});

it("finds a person's family by name, also when two families share it", () => {
  const same = [{ id: "h1", name: "Smith" }, { id: "h2", name: "Smith" }, { id: "h3", name: "Jones" }];
  const cat = account("cat", "kid", ["h2", "kid"]);
  expect(familyOf(same, [ann, cat], "Smith", "cat")?.id).toBe("h2");
  expect(familyOf(same, [ann, cat], "Smith", "ann")?.id).toBe("h1");
  expect(familyOf(same, [], "Jones", "gone")?.id).toBe("h3");
  expect(familyOf(same, [cat], "Renamed", "cat")).toBeUndefined();
});

it("names the role in that family, not the account's", () => {
  expect(roleInFamily(bob, "h1")).toBe("Parent");
  expect(roleInFamily(bob, "h2")).toBe("Owner");
  expect(roleInFamily(ann, "h1")).toBe("Admin · Owner");
  expect(roleInFamily(kid, "h1")).toBe("Child");
  expect(roleInFamily(loner)).toBe("Parent");
});
