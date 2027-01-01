import { describe, expect, it } from "vitest";
import { addCardsMode, cardsPageFor, cardsPagesFor } from "./addCards";
import { navAccess } from "./households";
import type { User } from "./types";

const person = (role: "owner" | "parent" | "kid", addCards?: User["addCards"]): Pick<User, "role" | "serverAdmin" | "household" | "addCards"> => ({
  role: role === "kid" ? "kid" : "parent",
  household: { id: "h", name: "H", role },
  addCards,
});
const admin = { role: "admin" as const, serverAdmin: true, household: null };

describe("who may add cards", () => {
  it("opens Cards to the server admin and to parents whose family may add", () => {
    expect(navAccess(admin, true).cards).toBe(true);
    expect(navAccess(person("owner", "ask"), true).cards).toBe(true);
    expect(navAccess(person("parent", "auto"), true).cards).toBe(true);
    expect(navAccess(person("parent", "off"), true).cards).toBe(false);
    expect(navAccess(person("parent", "ask"), true).admin).toBe(false);
  });

  it("means only the server admin on an older server", () => {
    expect(addCardsMode(admin)).toBe("auto");
    expect(addCardsMode(person("owner"))).toBe("off");
  });

  it("never opens it to a child or a locked screen", () => {
    expect(navAccess(person("kid", "auto"), true).cards).toBe(false);
    expect(navAccess(person("owner", "auto"), false).cards).toBe(false);
  });

  it("gives parents only the two ways to add", () => {
    expect(cardsPagesFor(false)).toEqual(["", "create", "original"]);
    for (const page of ["import", "sources", "print"] as const) {
      expect(cardsPageFor(page, false)).toBe("");
      expect(cardsPageFor(page, true)).toBe(page);
    }
    expect(cardsPageFor("original", false)).toBe("original");
  });
});
