/** Free audio sources (LibriVox, Internet Archive): the search request, what a result shows, and plain error text. */
import { durationText } from "./cardsCreate";

export type SourceId = "librivox" | "archive";

export const SOURCE_LIST: { id: SourceId; name: string }[] = [
  { id: "librivox", name: "LibriVox" },
  { id: "archive", name: "Internet Archive" },
];

export const SEARCH_URL = "/api/admin/sources/search";
export const IMPORT_URL = "/api/admin/sources/import";

export const sourceName = (id: SourceId) => SOURCE_LIST.find((s) => s.id === id)?.name ?? id;

export interface SourceResult {
  id: string;
  source: SourceId;
  title: string;
  author: string;
  description: string;
  language: string;
  /** Seconds. */
  duration: number | null;
  coverUrl: string | null;
  trackCount: number | null;
}

export interface SourcePage {
  results: SourceResult[];
  page: number;
  hasMore: boolean;
}

export const searchUrl = (source: SourceId, q: string, page: number) => `${SEARCH_URL}?${new URLSearchParams({ source, q: q.trim(), page: String(page) })}`;

/** The length line of a result, or "" when the source did not say. */
export function lengthText(result: Pick<SourceResult, "duration" | "trackCount">): string {
  const time = result.duration && result.duration > 0 ? durationText(result.duration) : "";
  const n = result.trackCount;
  const parts = n && n > 0 ? `${n} ${n === 1 ? "part" : "parts"}` : "";
  return [time, parts].filter(Boolean).join(" · ");
}

/** The author, language and length of a result on one line. */
export const resultMeta = (result: SourceResult) => [result.author, result.language, lengthText(result)].filter(Boolean).join(" · ");

/** Words for a search that failed. `status` 0 means the request never got an answer. */
export function searchProblem(source: SourceId, status: number, detail = ""): string {
  if (status === 0 || status >= 500) return `Couldn't reach ${sourceName(source)}. Try again.`;
  if (status === 400) return detail || "Type a title or an author to search for.";
  return detail || "The search did not work. Try again.";
}

/** Words for an import that did not start. */
export function importProblem(status: number, detail = ""): string {
  if (status === 409) return detail || "Another free-audio import is running. Wait for it to finish or stop it.";
  if (status === 422) return detail || "That item can't be imported.";
  return detail || "The import did not start. Try again.";
}

export const searchEmptyMessage = (source: SourceId, q: string) => `Nothing found for "${q.trim()}" on ${sourceName(source)}. Try fewer or different words.`;
