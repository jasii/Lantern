import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createShelfStore, shelfAction, NOTICE_MS, type ShelfChild } from "./curatedShelves";

const mia = { id: "m", username: "Mia", slugs: ["b"] };
const sam = { id: "s", username: "Sam", slugs: [] as string[] };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
let calls: string[];
let answer: (method: string, url: string) => Response | Promise<Response>;

beforeEach(() => {
  calls = [];
  vi.useFakeTimers();
  vi.stubGlobal("fetch", async (url: string, init: RequestInit = {}) => {
    const method = init.method ?? "GET";
    calls.push(`${method} ${url}${init.body ? ` ${init.body}` : ""}`);
    return answer(method, url);
  });
});
afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

async function loaded(...children: (typeof mia)[]) {
  answer = (method) => json(method === "GET" ? { children } : { slugs: [] });
  const store = createShelfStore();
  await store.load();
  calls = [];
  return store;
}

const view = (store: ReturnType<typeof createShelfStore>, slug: string) => JSON.parse(store.snapshot(slug)) as ShelfChild[];

describe("curated shelves", () => {
  it("has no button without a curated child, or when the shelves can't be read", async () => {
    expect(shelfAction(view(await loaded(), "a"))).toBeNull();
    answer = () => json({ detail: "no" }, 500);
    const store = createShelfStore();
    await store.load();
    expect(shelfAction(view(store, "a"))).toBeNull();
  });

  it("adds straight away with one child, and takes off again", async () => {
    const store = await loaded(mia);
    expect(shelfAction(view(store, "a"))).toEqual({ on: false, label: "Add to Mia's shelf", direct: "m" });
    await store.toggle("m", "a", "Book a");
    expect(calls).toEqual(['POST /api/household/children/m/shelf {"slug":"a"}']);
    expect(shelfAction(view(store, "a"))).toEqual({ on: true, label: "Remove from Mia's shelf", direct: "m" });
    expect(store.notice()).toEqual({ text: "Added Book a to Mia's shelf.", error: false });
    calls = [];
    await store.toggle("m", "a", "Book a");
    expect(calls).toEqual(["DELETE /api/household/children/m/shelf/a"]);
    expect(view(store, "a")[0].on).toBe(false);
    vi.advanceTimersByTime(NOTICE_MS);
    expect(store.notice()).toBeNull();
  });

  it("opens a menu with several children, filled when any of them has the book", async () => {
    const store = await loaded(mia, sam);
    expect(shelfAction(view(store, "b"))).toEqual({ on: true, label: "Add to a child's shelf", direct: null });
    expect(shelfAction(view(store, "a"))).toEqual({ on: false, label: "Add to a child's shelf", direct: null });
    expect(view(store, "b").map((c) => c.on)).toEqual([true, false]);
  });

  it("encodes the slug in the path", async () => {
    const store = await loaded({ ...mia, slugs: ["a b?#"] });
    await store.toggle("m", "a b?#", "Odd");
    expect(calls).toEqual(["DELETE /api/household/children/m/shelf/a%20b%3F%23"]);
  });

  it("shows the change at once, ignores a second tap, and only changes that book", async () => {
    const store = await loaded(mia);
    let finish!: (r: Response) => void;
    answer = () => new Promise<Response>((resolve) => (finish = resolve));
    const other = store.snapshot("c");
    const first = store.toggle("m", "a", "Book a");
    expect(view(store, "a")[0].on).toBe(true);
    expect(store.snapshot("c")).toBe(other);
    await store.toggle("m", "a", "Book a");
    finish(json({ slugs: ["b", "a"] }));
    await first;
    expect(calls).toHaveLength(1);
    expect(view(store, "a")[0].on).toBe(true);
  });

  it("takes the change back and says why when the server refuses", async () => {
    const store = await loaded(mia);
    answer = () => json({ detail: "Card not found" }, 404);
    await store.toggle("m", "a", "Book a");
    expect(view(store, "a")[0].on).toBe(false);
    expect(store.notice()).toEqual({ text: "Card not found", error: true });
  });

  it("asks again when a change was saved while the shelves were on their way", async () => {
    const store = await loaded(mia);
    let finish!: (r: Response) => void;
    answer = () => new Promise<Response>((resolve) => (finish = resolve));
    const load = store.load();
    const stale = finish;
    answer = (method) => json(method === "GET" ? { children: [{ ...mia, slugs: ["b", "a"] }] } : { slugs: ["b", "a"] });
    await store.toggle("m", "a", "Book a");
    stale(json({ children: [mia] }));
    await load;
    expect(view(store, "a")[0].on).toBe(true);
  });
});
