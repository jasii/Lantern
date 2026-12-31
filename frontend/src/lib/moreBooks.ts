import type { Card } from "./types";

/** Cards per page: the same as the parent's library page. */
export const MORE_BOOKS_PAGE_SIZE = 24;

/** Books a child's "More books" view may offer: cards with no tracks cannot be played, so they are left out. */
export const addableCards = (cards: Card[]): Card[] => cards.filter((c) => c.tracks.length > 0);

/** One page of a list. A page past the end (after a filter shrank the list) counts as the last page. */
export function pageOf<T>(list: T[], page: number, size = MORE_BOOKS_PAGE_SIZE) {
  const pages = Math.max(1, Math.ceil(list.length / size));
  const current = Math.min(Math.max(1, Math.floor(page) || 1), pages);
  return { items: list.slice((current - 1) * size, current * size), page: current, pages };
}
