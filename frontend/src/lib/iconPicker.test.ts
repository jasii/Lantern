import { afterEach, describe, expect, it, vi } from "vitest";
import { addPage, debounce, emptyResults, hasMore, iconLabel, iconsUrl, type LibraryIcon } from "./iconPicker";

vi.mock("./api", () => ({ getJson: vi.fn() }));

const icon = (id: string, titles: string[] = []): LibraryIcon => ({ id, url: `/icons/${id}.png`, titles, count: 1 });

describe("icon picker paging", () => {
  it("builds the search url", () => {
    expect(iconsUrl(" star wars ", 2)).toBe("/api/admin/icons?q=star%20wars&page=2&page_size=60");
  });

  it("replaces on page 1 and appends after", () => {
    const first = addPage(emptyResults, 1, { items: [icon("a"), icon("b")], total: 3 });
    expect(first).toEqual({ items: [icon("a"), icon("b")], total: 3, page: 1 });
    expect(hasMore(first)).toBe(true);
    const second = addPage(first, 2, { items: [icon("b"), icon("c")], total: 3 });
    expect(second.items.map((i) => i.id)).toEqual(["a", "b", "c"]);
    expect(hasMore(second)).toBe(false);
    expect(addPage(second, 1, { items: [icon("z")], total: 1 }).items).toEqual([icon("z")]);
  });

  it("has nothing more before the first page", () => {
    expect(hasMore(emptyResults)).toBe(false);
  });

  it("names an icon by its first title", () => {
    expect(iconLabel(icon("a", ["", "Moon"]))).toBe("Moon");
    expect(iconLabel(icon("a"))).toBe("Icon");
  });
});

describe("debounce", () => {
  afterEach(() => vi.useRealTimers());

  it("runs once after the last call", () => {
    vi.useFakeTimers();
    const fn = vi.fn();
    const run = debounce(fn, 300);
    run("a");
    vi.advanceTimersByTime(200);
    run("b");
    vi.advanceTimersByTime(299);
    expect(fn).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(fn).toHaveBeenCalledOnce();
    expect(fn).toHaveBeenCalledWith("b");
  });

  it("can be cancelled", () => {
    vi.useFakeTimers();
    const fn = vi.fn();
    const run = debounce(fn, 100);
    run();
    run.cancel();
    vi.advanceTimersByTime(500);
    expect(fn).not.toHaveBeenCalled();
  });
});
