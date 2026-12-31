import { describe, expect, it } from "vitest";
import { DEFAULT_ROUTE, parseHash, samePage, toHash } from "./route";

describe("hash routes", () => {
  it.each([
    "#/library",
    "#/library?cat=collections&coll=Space&lang=es&age=9%2B&sort=recent&q=moon&page=3",
    "#/card/a%20b",
    "#/cards",
    "#/cards/create",
    "#/cards/import",
    "#/admin/people/42",
    "#/admin/accounts",
    "#/admin/accounts/42",
    "#/admin/accounts/new",
    "#/admin/accounts/sharing/h%201",
    "#/admin/system",
    "#/admin/system/ai",
    "#/admin/system/pictures",
    "#/family/listening",
    "#/family/children",
    "#/family/children/42",
    "#/family/children/new",
    "#/settings",
    "#/library?recap=1",
    "#/cards/sources",
    "#/cards/original",
    "#/cards/print",
  ])("round-trips %s", (hash) => {
    expect(toHash(parseHash(hash))).toBe(hash);
  });

  it("sends the old upload and Audiobookshelf addresses somewhere that exists", () => {
    expect(toHash(parseHash("#/upload"))).toBe("#/cards");
    expect(toHash(parseHash("#/admin/households"))).toBe("#/admin/accounts");
    expect(parseHash("#/admin/audiobookshelf").tab).toBe("overview");
    expect(parseHash("#/cards/nope").cardsPage).toBe("");
  });

  it("sends the old People and Family tabs to the page they were merged into", () => {
    expect(parseHash("#/family/people").familyTab).toBe("children");
    expect(parseHash("#/family/household").familyTab).toBe("children");
  });

  it("opens a child only under the Family tab, and forgets them on the way out", () => {
    const editing = parseHash("#/family/children/42");
    expect(editing.childId).toBe("42");
    expect(parseHash("#/family/children", editing).childId).toBe("");
    expect(parseHash("#/family/listening/42", editing).childId).toBe("");
    expect(samePage(editing, parseHash("#/family/children"))).toBe(false);
  });

  it("opens an account only under the Accounts tab, and forgets it on the way out", () => {
    const editing = parseHash("#/admin/accounts/42");
    expect(editing.accountId).toBe("42");
    expect(editing.personId).toBe("");
    expect(parseHash("#/admin/accounts", editing).accountId).toBe("");
    expect(parseHash("#/admin/people/7", editing)).toMatchObject({ accountId: "", personId: "7" });
    expect(toHash({ ...editing, tab: "people", personId: "7" })).toBe("#/admin/people/7");
    expect(samePage(editing, parseHash("#/admin/accounts"))).toBe(false);
  });

  it("opens a family's sharing under the Accounts tab, and forgets it on the way out", () => {
    const sharing = parseHash("#/admin/accounts/sharing/42");
    expect(sharing).toMatchObject({ tab: "accounts", sharingId: "42", accountId: "" });
    expect(parseHash("#/admin/accounts/7", sharing)).toMatchObject({ sharingId: "", accountId: "7" });
    expect(parseHash("#/admin/accounts", sharing).sharingId).toBe("");
    expect(toHash(parseHash("#/admin/accounts/sharing"))).toBe("#/admin/accounts");
  });

  it("falls back on unknown values", () => {
    expect(toHash(parseHash("#/nowhere?sort=toString&page=-2"))).toBe("#/library");
    expect(parseHash("#/library?age=4-7").filters.age).toBe("all");
    expect(parseHash("#/library?age=9%2B").filters.age).toBe("9+");
    expect(parseHash("#/admin/nope").tab).toBe("overview");
    expect(parseHash("#/admin/system/nope").section).toBe("");
    expect(parseHash("#/admin/people/ai").section).toBe("");
    expect(parseHash("#/family/nope").familyTab).toBe("children");
  });

  it("keeps library filters while another view is open", () => {
    const filtered = parseHash("#/library?cat=music");
    const card = parseHash("#/card/x", filtered);
    expect(card.filters.category).toBe("music");
    expect(DEFAULT_ROUTE.filters.category).toBe("all");
  });

  it("tells another page from the recap opening over this one", () => {
    const same = (a: string, b: string) => samePage(parseHash(a), parseHash(b));
    expect(same("#/library", "#/library?recap=1")).toBe(true);
    expect(same("#/card/x", "#/library")).toBe(false);
    expect(same("#/library", "#/library?page=2")).toBe(false);
    expect(same("#/admin/people", "#/admin/people/42")).toBe(false);
  });
});
