import { describe, expect, it } from "vitest";
import { allPicked, booksEmptyMessage, checkAddress, pageCount, toggleItem, togglePage, type AbsItem } from "./absSources";

const item = (id: string, added = false): AbsItem => ({
  id,
  title: id,
  subtitle: "",
  author: "",
  narrator: "",
  series: "",
  duration: 0,
  year: "",
  added,
  cardSlug: added ? "AAAAA" : null,
  coverUrl: "",
});

describe("selection", () => {
  it("keeps picks across pages", () => {
    let sel = toggleItem(new Map(), item("a"), true);
    sel = togglePage(sel, [item("b"), item("c")]);
    expect([...sel.keys()]).toEqual(["a", "b", "c"]);
  });

  it("select-all skips books already added and toggles back off", () => {
    const page = [item("a"), item("b", true), item("c")];
    const on = togglePage(new Map(), page);
    expect([...on.keys()]).toEqual(["a", "c"]);
    expect(allPicked(on, page)).toBe(true);
    expect(togglePage(on, page).size).toBe(0);
  });

  it("does not mutate the old selection", () => {
    const sel = new Map();
    toggleItem(sel, item("a"), true);
    expect(sel.size).toBe(0);
  });
});

describe("helpers", () => {
  it("counts pages", () => {
    expect(pageCount(0, 24)).toBe(1);
    expect(pageCount(25, 24)).toBe(2);
  });

  it("checks the address", () => {
    expect(checkAddress("https://abs.example.com/")).toBe("");
    expect(checkAddress("ftp://x.test")).not.toBe("");
    expect(checkAddress("abs.example.com")).not.toBe("");
    expect(checkAddress("http://u:p@x.test")).not.toBe("");
  });
});

describe("booksEmptyMessage", () => {
  it("repeats the search", () => {
    expect(booksEmptyMessage("  moon ", "all")).toBe('No books match "moon".');
  });
  it("explains an empty list without a search", () => {
    expect(booksEmptyMessage("", "new")).toBe("Every book here is already a card.");
    expect(booksEmptyMessage("", "all")).toBe("This library has no books.");
  });
});
