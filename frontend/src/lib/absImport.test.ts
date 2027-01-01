import { describe, expect, it } from "vitest";
import {
  acceptAll,
  acceptAllTracks,
  initialTracks,
  pendingTracks,
  suggestionCount,
  artForRows,
  artToApply,
  hasTrackEdits,
  titleChanges,
  tracksForRows,
  tracksToApply,
  type RowTracks,
  withLoadedTracks,
  collectionBody,
  everyone,
  initialRows,
  jobItems,
  percent,
  retryBody,
  setCollectionForAll,
  setLanguageForAll,
  summary,
  toggleHousehold,
  householdsBody,
  type ImportJob,
  type SuggestResponse,
} from "./absImport";
import type { AbsItem } from "./absSources";

const item = (id: string): AbsItem => ({ id, title: `Title ${id}`, subtitle: "", author: "Au", narrator: "", series: "", duration: 0, year: "", added: false, cardSlug: null, coverUrl: `/c/${id}` });

const meta = (title: string) => ({ title, author: "Ann", narrator: "", series: "", description: "A tale.", genres: [], duration: 10, language: "" });
const response = (ai: boolean): SuggestResponse => ({
  aiReady: ai,
  languages: ["English", "Spanish"],
  categories: ["Stories"],
  ageRanges: ["4-7"],
  collections: [{ id: "3", name: "Fairy Tales" }],
  items: [
    { itemId: "a", added: false, cardSlug: null, metadata: meta("A"), error: null, ai, aiError: null, suggestion: { title: "Better A", author: "Ann", category: "Stories", age: "4-7", description: "Nice.", collection: { id: "3", name: "Fairy Tales" }, language: "Spanish" }, tracks: [], trackTitles: {}, trackError: null },
    { itemId: "b", added: false, cardSlug: null, metadata: null, error: "Not found", ai: false, aiError: null, suggestion: null, tracks: [], trackTitles: {}, trackError: null },
  ],
});

describe("review rows", () => {
  it("start from Audiobookshelf and take suggestions when asked", () => {
    const rows = initialRows([item("a"), item("b")], response(true));
    expect(rows[0]).toMatchObject({ title: "A", category: "", collection: { kind: "none" } });
    expect(rows[0].suggestion?.title).toBe("Better A");
    expect(rows[1].problem).toBe("Not found");
    const accepted = acceptAll(rows);
    expect(accepted[0]).toMatchObject({ title: "Better A", category: "Stories", age: "4-7", collection: { kind: "existing", id: "3" } });
    expect(accepted[1]).toEqual(rows[1]);
  });

  it("has no suggestions without the AI", () => {
    const rows = initialRows([item("a")], response(false));
    expect(rows[0].suggestion).toBeNull();
    expect(acceptAll(rows)).toEqual(rows);
  });

  it("sets one collection for every row", () => {
    const rows = setCollectionForAll(initialRows([item("a")], response(true)), { kind: "new", name: "Batch" });
    expect(rows[0].collection).toEqual({ kind: "new", name: "Batch" });
  });

  it("builds the job without problem rows or empty values", () => {
    const rows = initialRows([item("a"), item("b")], response(true));
    rows[0].category = "  ";
    rows[0].collection = { kind: "new", name: " Series " };
    expect(jobItems(rows)).toEqual([{ itemId: "a", overrides: { title: "A", author: "Ann" }, collection: { newName: "Series" } }]);
    expect(collectionBody({ kind: "new", name: " " })).toBeUndefined();
  });
});

describe("suggested language and track names", () => {
  const withTracks = (ai: boolean): SuggestResponse => {
    const r = response(ai);
    const tracks = [{ num: 1, title: "Story", duration: 1 }, { num: 2, title: "Story", duration: 1 }, { num: 3, title: "Story", duration: 1 }];
    r.items[0] = { ...r.items[0], tracks, trackTitles: { "1": "Part 1", "2": "Part 2", "3": "Part 3" } };
    return r;
  };

  it("takes the suggested language, and keeps the current one when it is blank", () => {
    const rows = initialRows([item("a")], response(true));
    rows[0].language = "French";
    expect(acceptAll(rows)[0].language).toBe("Spanish");
    rows[0].suggestion = { ...rows[0].suggestion!, language: "" };
    expect(acceptAll(rows)[0].language).toBe("French");
  });

  it("counts track suggestions with the AI off", () => {
    const rows = initialRows([item("a")], withTracks(false));
    expect(rows[0].suggestion).toBeNull();
    expect(suggestionCount(rows)).toBe(1);
    expect(suggestionCount(initialRows([item("a")], response(false)))).toBe(0);
  });

  it("starts tracks loaded from the response", () => {
    const tracks = initialTracks(withTracks(false));
    expect(tracks.a.loaded).toHaveLength(3);
    expect(tracks.b).toBeUndefined();
  });

  it("fills the title boxes but keeps a typed title", () => {
    const rows = initialRows([item("a")], withTracks(false));
    const tracks = initialTracks(withTracks(false));
    tracks.a.titles[2] = "My own";
    expect(pendingTracks(tracks.a, rows[0].trackTitles).map((t) => t.num)).toEqual([1, 3]);
    const accepted = acceptAllTracks(rows, tracks);
    expect(accepted.a.titles).toEqual({ 1: "Part 1", 2: "My own", 3: "Part 3" });
    expect(titleChanges(accepted.a)).toEqual({ "1": "Part 1", "2": "My own", "3": "Part 3" });
    expect(pendingTracks(accepted.a, rows[0].trackTitles)).toEqual([]);
  });
});

describe("language and left-out books", () => {
  it("sets one language for every book that is still in", () => {
    const rows = initialRows([item("a"), item("c")], { ...response(true), items: [...response(true).items.slice(0, 1), { ...response(true).items[0], itemId: "c" }] });
    rows[1].skipped = true;
    const out = setLanguageForAll(rows, "Spanish");
    expect(out.map((r) => r.language)).toEqual(["Spanish", ""]);
  });

  it("sends the language and drops left-out books", () => {
    const rows = initialRows([item("a"), item("c")], { ...response(true), items: [response(true).items[0], { ...response(true).items[0], itemId: "c" }] });
    rows[0].language = " French ";
    rows[1].skipped = true;
    expect(jobItems(rows).map((i) => [i.itemId, i.overrides.language])).toEqual([["a", "French"]]);
  });
});

describe("households", () => {
  it("default to all and switch to a list", () => {
    expect(householdsBody(everyone)).toEqual(["all"]);
    const some = toggleHousehold(everyone, "h1", true);
    expect(some).toEqual({ all: false, ids: ["h1"] });
    expect(householdsBody(toggleHousehold(some, "h1", false))).toEqual([]);
  });
});

const job = (over: Partial<ImportJob>): ImportJob => ({
  id: "j",
  sourceId: "s",
  status: "done",
  total: 3,
  done: 3,
  counts: { created: 1, exists: 1, error: 1 },
  results: [
    { itemId: "a", title: "A", status: "created" },
    { itemId: "b", title: "B", status: "exists" },
    { itemId: "c", title: "C", status: "error", message: "x" },
  ],
  items: [
    { itemId: "a", overrides: {} },
    { itemId: "b", overrides: {} },
    { itemId: "c", overrides: { title: "C" } },
  ],
  batchCollection: null,
  households: ["all"],
  ...over,
});

describe("job", () => {
  it("reports progress and a summary", () => {
    expect(percent(job({ done: 1 }))).toBe(33);
    expect(percent(job({ total: 0, done: 0 }))).toBe(0);
    expect(summary(job({}))).toBe("All done. 1 made, 1 already cards, 1 failed.");
    expect(summary(job({ status: "running", done: 2 }))).toContain("2 of 3 done");
  });

  it("retries only what failed, or was never reached", () => {
    expect(retryBody(job({})).items.map((i) => i.itemId)).toEqual(["c"]);
    const cancelled = job({ status: "cancelled", done: 1, results: [{ itemId: "a", title: "A", status: "created" }] });
    expect(retryBody(cancelled).items.map((i) => i.itemId)).toEqual(["b", "c"]);
    expect(retryBody(job({})).households).toEqual(["all"]);
  });
});

describe("chosen pictures", () => {
  const file = (n: string) => new File(["x"], n, { type: "image/png" });
  const results = [
    { itemId: "a", title: "A", status: "created" as const, slug: "a-1" },
    { itemId: "b", title: "B", status: "exists" as const, slug: "b-1" },
    { itemId: "c", title: "C", status: "error" as const },
    { itemId: "d", title: "D", status: "created" as const, slug: "d-1" },
  ];
  it("maps made cards to their picture by book", () => {
    const art = { a: file("a.png"), b: file("b.png"), c: file("c.png") };
    expect(artToApply(results, art, new Set()).map((x) => [x.itemId, x.slug])).toEqual([["a", "a-1"]]);
  });
  it("skips pictures already tried", () => {
    expect(artToApply(results, { a: file("a.png") }, new Set(["a"]))).toEqual([]);
  });
  it("drops pictures of books left out", () => {
    const rows = initialRows([item("a"), item("b")], response(false));
    rows[1].skipped = true;
    expect(Object.keys(artForRows(rows, { a: file("a.png"), b: file("b.png") }))).toEqual(["a"]);
  });
});

describe("track choices", () => {
  const edit = (titles: Record<number, string>, icons: RowTracks["icons"] = {}): RowTracks => ({
    loaded: [{ num: 1, title: "One", duration: 1 }, { num: 2, title: "Two", duration: 1 }],
    titles,
    icons,
  });
  it("sends only titles that changed", () => {
    expect(titleChanges(edit({ 1: "One", 2: "  Second ", 3: "x" }))).toEqual({ "2": "Second" });
    expect(titleChanges(edit({ 1: "", 2: " " }))).toEqual({});
  });
  it("knows when there is anything to send", () => {
    expect(hasTrackEdits(edit({}))).toBe(false);
    expect(hasTrackEdits(edit({}, { 2: { kind: "library", id: "i", url: "/i" } }))).toBe(true);
  });
  it("maps made cards to their track choices", () => {
    const results = [
      { itemId: "a", title: "A", status: "created" as const, slug: "a-1" },
      { itemId: "b", title: "B", status: "error" as const },
    ];
    const chosen = { a: edit({ 1: "New" }), b: edit({ 1: "New" }) };
    expect(tracksToApply(results, chosen, new Set()).map((x) => x.slug)).toEqual(["a-1"]);
    expect(tracksToApply(results, chosen, new Set(["a"]))).toEqual([]);
    const rows = initialRows([item("a"), item("b")], response(false));
    rows[1].skipped = true;
    expect(Object.keys(tracksForRows(rows, { a: edit({ 1: "New" }), b: edit({ 1: "New" }) }))).toEqual(["a"]);
    expect(tracksForRows(rows, { a: edit({}) })).toEqual({});
  });
});

describe("applying once per card", () => {
  const file = (n: string) => new File(["x"], n, { type: "image/png" });
  it("sends each book's picture and tracks once while the job is polled", () => {
    const art = { a: file("a.png"), b: file("b.png") };
    const chosen = { a: { loaded: [{ num: 1, title: "One", duration: 1 }], titles: { 1: "New" }, icons: {} } as RowTracks };
    const triedArt = new Set<string>();
    const triedTracks = new Set<string>();
    const sent: string[] = [];
    const poll = (results: Parameters<typeof artToApply>[0]) => {
      for (const a of artToApply(results, art, triedArt)) (triedArt.add(a.itemId), sent.push(`art:${a.itemId}`));
      for (const t of tracksToApply(results, chosen, triedTracks)) (triedTracks.add(t.itemId), sent.push(`tracks:${t.itemId}`));
    };
    const a = { itemId: "a", title: "A", status: "created" as const, slug: "a-1" };
    poll([a]);
    poll([a]);
    poll([a, { itemId: "b", title: "B", status: "created" as const, slug: "b-1" }]);
    poll([a, { itemId: "b", title: "B", status: "created" as const, slug: "b-1" }]);
    expect(sent).toEqual(["art:a", "tracks:a", "art:b"]);
  });
  it("keeps typed titles and icons when the track list is reloaded", () => {
    const icon = { kind: "library" as const, id: "i", url: "/i" };
    const edit: RowTracks = { loaded: [{ num: 1, title: "Old", duration: 1 }], titles: { 1: "Mine" }, icons: { 1: icon } };
    const same = withLoadedTracks(edit, [{ num: 1, title: "Old", duration: 1 }]);
    expect(same).toBe(edit);
    const next = withLoadedTracks(edit, [{ num: 1, title: "New book title", duration: 1 }]);
    expect(next.loaded[0].title).toBe("New book title");
    expect(next.titles).toEqual({ 1: "Mine" });
    expect(next.icons).toEqual({ 1: icon });
  });
});

describe("full descriptions", () => {
  const longText = `${"A sentence that goes on. ".repeat(40)}The end.`;
  const longResponse = (): SuggestResponse => {
    const r = response(false);
    r.items[0].metadata = { ...meta("A"), description: longText };
    return r;
  };

  it("starts with the whole description and does not send it unchanged", () => {
    const rows = initialRows([item("a")], longResponse());
    expect(rows[0].description).toBe(longText);
    expect(rows[0].description.length).toBeGreaterThan(200);
    expect(jobItems(rows)[0].overrides.description).toBeUndefined();
  });

  it("sends a description the admin changed, even over 5000 characters of source", () => {
    const rows = initialRows([item("a")], longResponse());
    rows[0].description = `${longText} More.`;
    expect(jobItems(rows)[0].overrides.description).toBe(`${longText} More.`);
  });
});
