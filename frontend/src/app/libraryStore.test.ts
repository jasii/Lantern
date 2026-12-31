import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { clearLibraryCache, createLibrary, savedLibraryKey } from "./libraryStore";

const db = new Map<string, unknown>();
const get = vi.fn();
const put = vi.fn();
vi.mock("../offline/idb", () => ({
  idbGet: (_: string, key: string) => get(key),
  idbPut: (_: string, key: string, value: unknown) => put(key, value),
  idbDelete: async (_: string, key: string) => void db.delete(key),
}));

const card = (slug: string) => ({ slug, tracks: [], inUpNext: false });
const reply = (slugs: string[], etag?: string) =>
  new Response(JSON.stringify({ cards: slugs.map(card) }), { headers: etag ? { ETag: etag } : {} });
const notModified = () => new Response(null, { status: 304 });
const saved = (slugs: string[], etag: string | null = null) => ({ data: { cards: slugs.map(card) }, etag });
const save = (userId: string, slugs: string[], etag: string | null = null) => db.set(savedLibraryKey(userId), saved(slugs, etag));
const slugsOf = (cards: { slug: string }[]) => cards.map((c) => c.slug);
const shown = (store: ReturnType<typeof createLibrary>) => slugsOf(store.getSnapshot().cards);
const tick = () => new Promise((resolve) => setTimeout(resolve, 0));
/** A promise and the function that settles it. */
function later<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => (resolve = r));
  return { promise, resolve };
}

const fetched = vi.fn();
const sentEtag = (call: number) => (fetched.mock.calls[call][1].headers as Headers).get("If-None-Match");
const local = new Map<string, string>();

beforeEach(() => {
  db.clear();
  local.clear();
  get.mockReset().mockImplementation(async (key: string) => db.get(key));
  put.mockReset().mockImplementation(async (key: string, value: unknown) => void db.set(key, value));
  fetched.mockReset();
  vi.stubGlobal("fetch", fetched);
  vi.stubGlobal("navigator", { onLine: true });
  vi.stubGlobal("localStorage", {
    get length() {
      return local.size;
    },
    key: (i: number) => [...local.keys()][i] ?? null,
    removeItem: (key: string) => void local.delete(key),
  });
});
afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("saved library copy", () => {
  it("shows the saved copy, then the server's answer, and saves it", async () => {
    save("a", ["old"]);
    const server = later<Response>();
    fetched.mockReturnValue(server.promise);
    const store = createLibrary("a");
    const done = store.load();
    await tick();
    expect(shown(store)).toEqual(["old"]);
    expect(store.getSnapshot()).toMatchObject({ loaded: false, restoring: false });
    server.resolve(reply(["new"], 'W/"2"'));
    await done;
    expect(shown(store)).toEqual(["new"]);
    expect(store.getSnapshot()).toMatchObject({ loaded: true, loadError: "" });
    expect(db.get(savedLibraryKey("a"))).toMatchObject({ etag: 'W/"2"', data: { cards: [{ slug: "new" }] } });
  });

  it("asks without waiting for a slow read, which never replaces the fresh answer", async () => {
    vi.useFakeTimers();
    const read = later<unknown>();
    get.mockReturnValue(read.promise);
    fetched.mockResolvedValue(reply(["new"], 'W/"2"'));
    const store = createLibrary("a");
    const done = store.load();
    await vi.advanceTimersByTimeAsync(300);
    await done;
    expect(sentEtag(0)).toBeNull();
    read.resolve(saved(["old"], 'W/"1"'));
    await vi.advanceTimersByTimeAsync(3000);
    expect(shown(store)).toEqual(["new"]);
  });

  it.each([
    ["missing", () => Promise.reject(new ReferenceError("indexedDB is not defined"))],
    ["hanging", () => new Promise(() => {})],
  ])("works with IndexedDB %s", async (_, broken) => {
    vi.useFakeTimers();
    get.mockImplementation(broken);
    put.mockImplementation(broken);
    fetched.mockResolvedValue(reply(["a"]));
    const store = createLibrary("a");
    const done = store.load();
    await vi.advanceTimersByTimeAsync(300);
    await done;
    expect(shown(store)).toEqual(["a"]);
    expect(store.getSnapshot()).toMatchObject({ loaded: true, loadError: "", restoring: false });
  });

  it("drops the old copy when a new one can't be saved", async () => {
    save("a", ["old"]);
    put.mockRejectedValue(new Error("QuotaExceededError"));
    fetched.mockResolvedValue(reply(["new"]));
    await createLibrary("a").load();
    await tick();
    expect(db.size).toBe(0);
  });

  it("keeps showing the saved books when the server fails, and waits for them before saying so", async () => {
    const read = later<unknown>();
    get.mockReturnValue(read.promise);
    fetched.mockRejectedValue(new TypeError("Failed to fetch"));
    vi.useFakeTimers();
    const store = createLibrary("a");
    const done = store.load();
    await vi.advanceTimersByTimeAsync(500);
    expect(store.getSnapshot().loaded).toBe(false);
    read.resolve(saved(["old"]));
    await done;
    expect(shown(store)).toEqual(["old"]);
    expect(store.getSnapshot().loaded).toBe(true);
    expect(store.getSnapshot().loadError).not.toBe("");
  });

  it("removes the old localStorage copies", async () => {
    local.set("lantern_library_a", "{}").set("lantern_library_b", "{}").set("lantern_theme", "dark");
    fetched.mockResolvedValue(reply([]));
    await createLibrary("a").load();
    expect([...local.keys()]).toEqual(["lantern_theme"]);
  });
});

describe("conditional requests", () => {
  it("sends the saved ETag and keeps the copy on 304", async () => {
    save("a", ["old"], 'W/"1"');
    fetched.mockResolvedValue(notModified());
    const store = createLibrary("a");
    await store.load();
    expect(sentEtag(0)).toBe('W/"1"');
    expect(shown(store)).toEqual(["old"]);
    expect(store.getSnapshot()).toMatchObject({ loaded: true, loadError: "" });
    expect(put).not.toHaveBeenCalled();
  });

  it("drops local changes on 304, and changes nothing when there are none", async () => {
    fetched.mockResolvedValueOnce(reply(["x"], 'W/"1"')).mockImplementation(async () => notModified());
    const store = createLibrary("a");
    await store.load();
    store.patch("x", () => ({ inUpNext: true }));
    expect(store.getSnapshot().cards[0].inUpNext).toBe(true);
    expect(slugsOf(await store.fetchCards())).toEqual(["x"]);
    expect(store.getSnapshot().cards[0].inUpNext).toBe(false);
    const listener = vi.fn();
    store.subscribe(listener);
    await store.fetchCards();
    expect(listener).not.toHaveBeenCalled();
    expect(sentEtag(2)).toBe('W/"1"');
    expect(put).toHaveBeenCalledTimes(1);
  });

  it("works with a server that sends no ETag, saving only a changed answer", async () => {
    fetched.mockImplementation(async () => reply(["x"]));
    const store = createLibrary("a");
    await store.load();
    store.patch("x", () => ({ inUpNext: true }));
    await store.fetchCards();
    expect(sentEtag(1)).toBeNull();
    expect(store.getSnapshot().cards[0].inUpNext).toBe(false);
    expect(put).toHaveBeenCalledTimes(1);
    fetched.mockImplementation(async () => reply(["x", "y"]));
    await store.fetchCards();
    expect(shown(store)).toEqual(["x", "y"]);
    expect(put).toHaveBeenCalledTimes(2);
  });

  it("does not let a slow earlier reply undo a later one", async () => {
    fetched.mockResolvedValueOnce(reply(["one"], 'W/"1"'));
    const store = createLibrary("a");
    await store.load();
    const slow = later<Response>();
    fetched.mockReturnValueOnce(slow.promise).mockResolvedValueOnce(reply(["two"], 'W/"2"'));
    const first = store.fetchCards();
    await tick();
    await store.fetchCards();
    slow.resolve(notModified());
    await first;
    expect(shown(store)).toEqual(["two"]);
  });
});

describe("sign-out and switching person", () => {
  it("is not brought back by a request still in flight", async () => {
    save("a", ["old"], 'W/"1"');
    const server = later<Response>();
    fetched.mockReturnValue(server.promise);
    const done = createLibrary("a").load();
    await tick();
    clearLibraryCache("a");
    server.resolve(reply(["new"], 'W/"2"'));
    await done;
    expect(db.size).toBe(0);
  });

  it("does not show a copy whose read finishes after sign-out", async () => {
    const read = later<unknown>();
    get.mockReturnValue(read.promise);
    fetched.mockReturnValue(new Promise(() => {}));
    const store = createLibrary("a");
    void store.load();
    clearLibraryCache("a");
    read.resolve(saved(["old"]));
    await tick();
    expect(shown(store)).toEqual([]);
  });

  it("gives each person only their own copy and ETag", async () => {
    save("a", ["mine"], 'W/"a"');
    fetched.mockReturnValue(new Promise(() => {}));
    const store = createLibrary("b");
    void store.load();
    await tick();
    expect(shown(store)).toEqual([]);
    expect(sentEtag(0)).toBeNull();
    expect(db.has(savedLibraryKey("a"))).toBe(true);
  });
});
