/** Audiobookshelf servers and books as the admin API describes them. The API key is never part of these. */
export interface AbsSource {
  id: string;
  name: string;
  baseUrl: string;
  hasKey: boolean;
  createdAt: number;
  lastOkAt: number | null;
  lastError: string | null;
}

export interface AbsLibrary {
  id: string;
  name: string;
}

export interface AbsItem {
  id: string;
  title: string;
  subtitle: string;
  author: string;
  narrator: string;
  series: string;
  duration: number;
  year: string;
  added: boolean;
  cardSlug: string | null;
  coverUrl: string;
}

export interface AbsItemPage {
  items: AbsItem[];
  total: number;
  page: number;
  limit: number;
  /** A search stopped at Audiobookshelf's limit, so there may be more matches. */
  truncated?: boolean;
}

export interface AbsDetail {
  id: string;
  title: string;
  subtitle: string;
  authors: string[];
  narrators: string[];
  series: { name: string; sequence: string }[];
  genres: string[];
  description: string;
  year: string;
  duration: number;
  chapters: { title: string; start: number; end: number }[];
  tracks: { index: number; title: string; duration: number }[];
  added: boolean;
  cardSlug: string | null;
  coverUrl: string;
}

export interface AbsFilterOptions {
  authors: { id: string; name: string }[];
  series: { id: string; name: string }[];
}

/** Books ticked so far, by id. Kept across pages, so each entry carries what the review step needs. */
export type Selection = ReadonlyMap<string, AbsItem>;

export function toggleItem(selection: Selection, item: AbsItem, on: boolean): Selection {
  const next = new Map(selection);
  if (on) next.set(item.id, item);
  else next.delete(item.id);
  return next;
}

/** Books already made into cards can't be picked again. */
export const pickable = (items: AbsItem[]) => items.filter((i) => !i.added);

export const allPicked = (selection: Selection, items: AbsItem[]) => {
  const rows = pickable(items);
  return rows.length > 0 && rows.every((i) => selection.has(i.id));
};

/** Select-all for one page: ticks every pickable book on it, or clears them when they are all ticked already. */
export function togglePage(selection: Selection, items: AbsItem[]): Selection {
  const on = !allPicked(selection, items);
  const next = new Map(selection);
  for (const item of pickable(items)) {
    if (on) next.set(item.id, item);
    else next.delete(item.id);
  }
  return next;
}

export const pageCount = (total: number, limit: number) => Math.max(1, Math.ceil(total / Math.max(1, limit)));

/** Same rule as the server: http(s) address, nothing after the host and path. Returns an error line, or "". */
export function checkAddress(raw: string): string {
  let url: URL;
  try {
    url = new URL(raw.trim());
  } catch {
    return "The address must start with http:// or https://";
  }
  if (url.protocol !== "http:" && url.protocol !== "https:") return "The address must start with http:// or https://";
  if (url.username || url.password || url.search || url.hash) return "The address can't contain a login, query or fragment";
  return "";
}

export type AddedFilter = "all" | "new";

/** What the book grid says when nothing is listed: it repeats the search so the cause is clear. */
export function booksEmptyMessage(query: string, added: AddedFilter): string {
  const q = query.trim();
  if (q) return `No books match "${q}".`;
  return added === "new" ? "Every book here is already a card." : "This library has no books.";
}
