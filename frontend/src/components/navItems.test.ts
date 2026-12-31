import { describe, expect, it } from "vitest";
import { NO_ACCESS, type NavAccess } from "../lib/households";
import { navItems, navPatch } from "./navItems";

const targets = (access: NavAccess, playing: boolean) => navItems(access, playing).map((i) => i.target);
const serverAdmin: NavAccess = { cards: true, admin: true, family: false };
const householdAdult: NavAccess = { cards: false, admin: false, family: true };

describe("navItems", () => {
  it("shows only Library for a child with nothing playing", () => {
    expect(targets(NO_ACCESS, false)).toEqual(["library"]);
  });

  it("adds Now Playing when something is playing", () => {
    expect(targets(NO_ACCESS, true)).toEqual(["library", "card"]);
  });

  it("gives household adults Family and no Cards or Admin", () => {
    expect(targets(householdAdult, false)).toEqual(["library", "family"]);
  });

  it("gives the server admin Cards and Admin", () => {
    expect(targets(serverAdmin, false)).toEqual(["library", "cards", "admin"]);
  });

  it("shows everything for a server admin who owns a household, with something playing", () => {
    expect(targets({ cards: true, admin: true, family: true }, true)).toEqual(["library", "card", "family", "cards", "admin"]);
  });
});

describe("navPatch", () => {
  it("opens Now Playing on the playing card", () => {
    expect(navPatch("card", "library", "bear")).toEqual({ view: "card", slug: "bear" });
  });

  it("returns to the Cards start screen from inside Cards, and otherwise just opens the view", () => {
    expect(navPatch("cards", "cards", "")).toEqual({ view: "cards", cardsPage: "" });
    expect(navPatch("cards", "library", "")).toEqual({ view: "cards" });
    expect(navPatch("library", "cards", "")).toEqual({ view: "library" });
  });

  it("opens Admin without the account that was being edited", () => {
    expect(navPatch("admin", "cards", "")).toEqual({ view: "admin", accountId: "", sharingId: "" });
  });

  it("opens Family on the family, not on a child", () => {
    expect(navPatch("family", "library", "")).toEqual({ view: "family", childId: "" });
    expect(navPatch("family", "family", "")).toEqual({ view: "family", childId: "" });
  });
});
