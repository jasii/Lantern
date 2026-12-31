import type { AbsItem } from "./absSources";
import { sendJson } from "./api";
import { setTrackIcon, uploadTrackIcon } from "./artApi";

/** What the review screen and the import job exchange with /api/admin/abs-import. */

export interface Suggestion {
  title: string;
  author: string;
  category: string;
  age: string;
  description: string;
  collection: { id: string; name: string } | { newName: string } | null;
  /** A language from the list the server sent, or "" for none. */
  language: string;
}

export interface SuggestEntry {
  itemId: string;
  added: boolean;
  cardSlug: string | null;
  metadata: { title: string; author: string; narrator: string; series: string; description: string; genres: string[]; duration: number; language: string } | null;
  error: string | null;
  suggestion: Suggestion | null;
  ai: boolean;
  aiError: string | null;
  /** The tracks the card would show, with new titles ("<num>": title) for the ones that should change. */
  tracks: PreviewTrack[];
  trackTitles: Record<string, string>;
  trackError: string | null;
}

export interface SuggestResponse {
  aiReady: boolean;
  languages: string[];
  categories: string[];
  ageRanges: string[];
  collections: { id: string; name: string }[];
  items: SuggestEntry[];
}

/** One collection choice: none, an existing one by key, or a new name. */
export type CollectionChoice = { kind: "none" } | { kind: "existing"; id: string } | { kind: "new"; name: string };

export interface ReviewRow {
  itemId: string;
  coverUrl: string;
  title: string;
  author: string;
  category: string;
  age: string;
  description: string;
  /** The description Audiobookshelf has: the form starts with it, and it is only sent when changed. */
  sourceDescription: string;
  language: string;
  collection: CollectionChoice;
  /** Left out of this batch for now; it can be put back. */
  skipped: boolean;
  suggestion: Suggestion | null;
  aiError: string | null;
  /** Suggested track titles by track number; nothing changes until they are accepted. */
  trackTitles: Record<string, string>;
  trackError: string | null;
  /** The book couldn't be read from Audiobookshelf, so it can't be made into a card. */
  problem: string | null;
}

export const NO_COLLECTION: CollectionChoice = { kind: "none" };

export function choiceFromSuggestion(s: Suggestion["collection"]): CollectionChoice {
  if (!s) return NO_COLLECTION;
  return "id" in s ? { kind: "existing", id: s.id } : { kind: "new", name: s.newName };
}

/** Rows start with what Audiobookshelf says. Suggestions are applied on request. */
export function initialRows(picked: AbsItem[], response: SuggestResponse): ReviewRow[] {
  const byId = new Map(response.items.map((e) => [e.itemId, e]));
  return picked.map((item) => {
    const entry = byId.get(item.id);
    const meta = entry?.metadata;
    return {
      itemId: item.id,
      coverUrl: item.coverUrl,
      title: meta?.title ?? item.title,
      author: meta?.author ?? item.author,
      category: "",
      age: "",
      description: meta?.description ?? "",
      sourceDescription: meta?.description ?? "",
      language: meta?.language?.trim() ?? "",
      collection: NO_COLLECTION,
      skipped: false,
      suggestion: entry?.ai ? entry.suggestion : null,
      aiError: entry?.aiError ?? null,
      trackTitles: entry?.trackTitles ?? {},
      trackError: entry?.trackError ?? null,
      problem: entry ? entry.error : "This book wasn't checked",
    };
  });
}

export function applySuggestion(row: ReviewRow): ReviewRow {
  const s = row.suggestion;
  if (!s) return row;
  // A blank language suggestion keeps the current one.
  return { ...row, title: s.title, author: s.author, category: s.category, age: s.age, description: s.description, collection: choiceFromSuggestion(s.collection), language: s.language || row.language };
}

export const acceptAll = (rows: ReviewRow[]): ReviewRow[] => rows.map(applySuggestion);

/** A book has a suggestion when the AI made one, or track titles are suggested (with or without the AI). */
export const hasSuggestion = (row: ReviewRow) => !!row.suggestion || Object.keys(row.trackTitles).length > 0;
export const suggestionCount = (rows: ReviewRow[]) => rows.filter(hasSuggestion).length;

/** The tracks as the server sent them, so opening a book's track list needs no request. */
export function initialTracks(response: SuggestResponse): ChosenTracks {
  const out: ChosenTracks = {};
  for (const e of response.items) if (e.tracks.length) out[e.itemId] = { loaded: e.tracks, titles: {}, icons: {} };
  return out;
}

/** Puts the suggested names in the title boxes. A title the admin already typed stays. */
export function applySuggestedTitles(edit: RowTracks, suggested: Record<string, string>): RowTracks {
  const titles = { ...edit.titles };
  for (const t of edit.loaded) {
    const next = suggested[String(t.num)];
    if (next && !(titles[t.num] ?? "").trim()) titles[t.num] = next;
  }
  return { ...edit, titles };
}

export const acceptTrackTitles = (row: ReviewRow, edit: RowTracks | undefined) => (edit ? applySuggestedTitles(edit, row.trackTitles) : edit);

/** The tracks whose suggested name is waiting: a suggestion exists and the title box is empty. */
export const pendingTracks = (edit: RowTracks, suggested: Record<string, string>) => edit.loaded.filter((t) => suggested[String(t.num)] && !(edit.titles[t.num] ?? "").trim());

export function acceptAllTracks(rows: ReviewRow[], tracks: ChosenTracks): ChosenTracks {
  const out = { ...tracks };
  for (const r of rows) {
    const next = acceptTrackTitles(r, tracks[r.itemId]);
    if (next) out[r.itemId] = next;
  }
  return out;
}

export const setLanguageForAll = (rows: ReviewRow[], language: string): ReviewRow[] => rows.map((r) => (r.skipped ? r : { ...r, language }));

export const setCollectionForAll = (rows: ReviewRow[], choice: CollectionChoice): ReviewRow[] => rows.map((r) => ({ ...r, collection: choice }));

/** The request body's collection, or undefined when none (or a new name left empty). */
export function collectionBody(choice: CollectionChoice): { id: string } | { newName: string } | undefined {
  if (choice.kind === "existing") return { id: choice.id };
  if (choice.kind === "new" && choice.name.trim()) return { newName: choice.name.trim() };
  return undefined;
}

export interface HouseholdChoice {
  all: boolean;
  ids: string[];
}

export const everyone: HouseholdChoice = { all: true, ids: [] };

export const householdsBody = (c: HouseholdChoice): string[] => (c.all ? ["all"] : c.ids);

export function toggleHousehold(c: HouseholdChoice, id: string, on: boolean): HouseholdChoice {
  return { all: false, ids: on ? [...c.ids.filter((x) => x !== id), id] : c.ids.filter((x) => x !== id) };
}

export interface JobItemBody {
  itemId: string;
  overrides: Record<string, string>;
  collection?: { id: string } | { newName: string } | null;
}

/** Books that will be made: readable, and not left out. */
export const readyRows = (rows: ReviewRow[]): ReviewRow[] => rows.filter((r) => !r.problem && !r.skipped);

export function jobItems(rows: ReviewRow[]): JobItemBody[] {
  return readyRows(rows)
    .map((r) => {
      const overrides: Record<string, string> = {};
      for (const key of ["title", "author", "category", "age", "description", "language"] as const) {
        const value = r[key].trim();
        // A description left as Audiobookshelf has it is not an override: a refresh keeps following it.
        if (value && !(key === "description" && value === r.sourceDescription.trim())) overrides[key] = value;
      }
      return { itemId: r.itemId, overrides, collection: collectionBody(r.collection) ?? null };
    });
}

export interface JobResult {
  itemId: string;
  title: string;
  status: "created" | "exists" | "error";
  slug?: string;
  cardId?: string;
  message?: string;
}

/** Pictures picked in the review form, by book (itemId). */
export type ChosenArt = Record<string, File>;

/** Pictures still to put on cards: the card exists, a picture was chosen, and it hasn't been tried yet. */
export function artToApply(results: JobResult[], art: ChosenArt, tried: ReadonlySet<string>): { itemId: string; slug: string; title: string; file: File }[] {
  const out: { itemId: string; slug: string; title: string; file: File }[] = [];
  for (const r of results) {
    const file = art[r.itemId];
    if (r.status === "created" && r.slug && file && !tried.has(r.itemId)) out.push({ itemId: r.itemId, slug: r.slug, title: r.title, file });
  }
  return out;
}

/** Chosen pictures for books that are actually going to be made. */
export function artForRows(rows: ReviewRow[], art: ChosenArt): ChosenArt {
  const out: ChosenArt = {};
  for (const r of readyRows(rows)) if (art[r.itemId]) out[r.itemId] = art[r.itemId];
  return out;
}

export interface PreviewTrack {
  num: number;
  title: string;
  duration: number;
  /** The number icon shown until another is chosen (none above 100). */
  iconUrl?: string | null;
}

/** An icon picked for a track before the card exists. */
export type TrackIconPick = { kind: "library"; id: string; url: string } | { kind: "upload"; file: File; name: string };

/** One book's track choices: the tracks as loaded, the typed titles ("" = keep) and the picked icons, by track number. */
export interface RowTracks {
  loaded: PreviewTrack[];
  titles: Record<number, string>;
  icons: Record<number, TrackIconPick>;
}

export type ChosenTracks = Record<string, RowTracks>;

/** Only titles that were typed and differ from the loaded ones, trimmed, by track number as the server wants them. */
export function titleChanges(edit: RowTracks): Record<string, string> {
  const out: Record<string, string> = {};
  for (const t of edit.loaded) {
    const next = (edit.titles[t.num] ?? "").trim();
    if (next && next !== t.title) out[String(t.num)] = next;
  }
  return out;
}

/** The same choices on a freshly loaded track list: typed titles and icons stay, the list behind them is replaced. */
export function withLoadedTracks(edit: RowTracks, loaded: PreviewTrack[]): RowTracks {
  const same = loaded.length === edit.loaded.length && loaded.every((t, i) => t.num === edit.loaded[i].num && t.title === edit.loaded[i].title);
  return same ? edit : { ...edit, loaded };
}

export const hasTrackEdits = (edit: RowTracks) => Object.keys(titleChanges(edit)).length > 0 || Object.keys(edit.icons).length > 0;

/** Track choices for books that will be made, without the empty ones. */
export function tracksForRows(rows: ReviewRow[], tracks: ChosenTracks): ChosenTracks {
  const out: ChosenTracks = {};
  for (const r of readyRows(rows)) if (tracks[r.itemId] && hasTrackEdits(tracks[r.itemId])) out[r.itemId] = tracks[r.itemId];
  return out;
}

/** Books whose card exists and whose track choices haven't been sent yet. */
export function tracksToApply(results: JobResult[], tracks: ChosenTracks, tried: ReadonlySet<string>): { itemId: string; slug: string; edit: RowTracks }[] {
  const out: { itemId: string; slug: string; edit: RowTracks }[] = [];
  for (const r of results) {
    const edit = tracks[r.itemId];
    if (r.status === "created" && r.slug && edit && !tried.has(r.itemId)) out.push({ itemId: r.itemId, slug: r.slug, edit });
  }
  return out;
}

/** Sends the track titles, then each icon, to a made card. Resolves with a message per part that failed. */
export async function applyTrackEdits(slug: string, edit: RowTracks): Promise<string[]> {
  const failed: string[] = [];
  const titles = titleChanges(edit);
  if (Object.keys(titles).length) {
    try {
      await sendJson(`/api/admin/cards/${encodeURIComponent(slug)}/tracks/titles`, "PUT", { titles });
    } catch (err) {
      failed.push(`track titles (${(err as Error).message})`);
    }
  }
  for (const [num, pick] of Object.entries(edit.icons)) {
    try {
      if (pick.kind === "library") await setTrackIcon(slug, Number(num), pick.id);
      else await uploadTrackIcon(slug, Number(num), pick.file);
    } catch (err) {
      failed.push(`icon for track ${num} (${(err as Error).message})`);
    }
  }
  return failed;
}

export interface ImportJob {
  id: string;
  sourceId: string;
  status: "running" | "done" | "cancelled" | "interrupted";
  total: number;
  done: number;
  counts: { created: number; exists: number; error: number };
  results: JobResult[];
  items: JobItemBody[];
  batchCollection: { id: string } | { newName: string } | null;
  households: string[];
}

export const percent = (job: Pick<ImportJob, "done" | "total">) => (job.total ? Math.min(100, Math.round((job.done / job.total) * 100)) : 0);

/** The body to try again just the books that failed. */
export function retryBody(job: ImportJob) {
  const failed = new Set(job.results.filter((r) => r.status === "error").map((r) => r.itemId));
  // A cancelled or interrupted job also leaves books that were never reached.
  const reached = new Set(job.results.map((r) => r.itemId));
  const items = job.items.filter((i) => failed.has(i.itemId) || (job.status !== "running" && job.status !== "done" && !reached.has(i.itemId)));
  return { sourceId: job.sourceId, items, batchCollection: job.batchCollection ?? undefined, households: job.households };
}

export function summary(job: ImportJob): string {
  const { created, exists, error } = job.counts;
  const parts = [`${created} made`];
  if (exists) parts.push(`${exists} already cards`);
  if (error) parts.push(`${error} failed`);
  const head = job.status === "running" ? `Making cards: ${job.done} of ${job.total} done` : job.status === "done" ? "All done" : job.status === "cancelled" ? "Stopped" : "Stopped early";
  return `${head}. ${parts.join(", ")}.`;
}
