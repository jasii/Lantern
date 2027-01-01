import type { Card } from "./types";

/** Cover URL per collection name, for collections with their own art. */
export type CollectionCovers = Record<string, string>;

/** The books in one child's age range. */
export interface AgeShelf {
  childId: string;
  name: string;
  slugs: string[];
}

export interface LibraryResponse {
  cards: Card[];
  collectionCovers: CollectionCovers;
  collectionThumbCovers: CollectionCovers;
  ageShelves: AgeShelf[];
}

function readCoverMap(raw: unknown): CollectionCovers {
  const covers: CollectionCovers = {};
  if (raw && typeof raw === "object") {
    for (const [name, url] of Object.entries(raw as Record<string, unknown>)) {
      if (typeof url === "string" && url) covers[name] = url;
    }
  }
  return covers;
}

function readAgeShelves(raw: unknown): AgeShelf[] {
  if (!Array.isArray(raw)) return [];
  return raw.flatMap((entry) => {
    const { childId, name, slugs } = (entry ?? {}) as Record<string, unknown>;
    if (typeof childId !== "string" || typeof name !== "string" || !Array.isArray(slugs)) return [];
    return [{ childId, name, slugs: slugs.filter((s): s is string => typeof s === "string") }];
  });
}

/** Reads `/api/library` (or an older cached copy that only had cards) without trusting its shape. */
export function parseLibrary(data: unknown): LibraryResponse {
  const raw = (data && typeof data === "object" ? data : {}) as {
    cards?: unknown;
    collectionCovers?: unknown;
    collectionThumbCovers?: unknown;
    ageShelves?: unknown;
  };
  const cards = Array.isArray(raw.cards) ? (raw.cards as Card[]) : [];
  return {
    cards,
    collectionCovers: readCoverMap(raw.collectionCovers),
    collectionThumbCovers: readCoverMap(raw.collectionThumbCovers),
    ageShelves: readAgeShelves(raw.ageShelves),
  };
}

/** A collection's tile cover: its own art, else the first card's cover. */
export const collectionCover = (name: string, covers: CollectionCovers, items: Card[]): string | undefined =>
  covers[name] ?? items[0]?.coverUrl;

/** A collection's thumbnail URL for fast grids: its custom thumbnail, else custom cover, else the first card's thumbnail/cover. */
export const collectionThumb = (
  name: string,
  thumbs: CollectionCovers,
  covers: CollectionCovers,
  items: Card[],
): string | undefined => thumbs[name] ?? covers[name] ?? items[0]?.thumbUrl ?? items[0]?.coverUrl;
