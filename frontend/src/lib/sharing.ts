/** What a household has been given, from GET /api/admin/sharing. */
export interface HouseholdShares {
  id: string;
  name: string;
  autoNewCards: boolean;
  /** Whether the family's parents may add cards; older servers leave it out. */
  addCards?: "off" | "ask" | "auto";
  /** Collection keys shared with the household. */
  collections: string[];
  /** Cards shared one by one. */
  cards: string[];
  /** How many cards the household sees in all. */
  visibleCount: number;
}

/** One household's shares with everything it could be given, from GET /api/admin/households/<id>/sharing. */
export interface HouseholdSharing extends HouseholdShares {
  choices: {
    collections: { key: string; name: string; count: number }[];
    library: { slug: string; title: string; author: string; thumb?: string | null }[];
  };
}

/** `items` with the picked ones first, each part in the order it had. */
export function pickedFirst<T>(items: readonly T[], picked: (item: T) => boolean): T[] {
  return [...items.filter(picked), ...items.filter((x) => !picked(x))];
}

export type ShareTarget = { kind: "collection" | "card"; id: string };

export const isSharedWith = (h: Pick<HouseholdShares, "collections" | "cards">, target: ShareTarget): boolean =>
  (target.kind === "card" ? h.cards : h.collections).includes(target.id);

/** Body for POST /api/admin/sharing/share and /unshare. */
export const shareBody = (households: string[], target: ShareTarget) => ({
  households,
  collections: target.kind === "collection" ? [target.id] : [],
  cards: target.kind === "card" ? [target.id] : [],
});

/** `list` with `item` added or removed, keeping order and no duplicates. */
export function withItem(list: string[], item: string, on: boolean): string[] {
  const rest = list.filter((x) => x !== item);
  return on ? [...rest, item] : rest;
}

/** "Shared with 2 of 3 households", for a card or collection. */
export function shareSummary(households: HouseholdShares[], target: ShareTarget): string {
  const n = households.filter((h) => isSharedWith(h, target)).length;
  if (households.length === 0) return "There are no families yet.";
  if (n === 0) return "Not shared with any family.";
  if (n === households.length) return households.length === 1 ? "Shared with the family." : "Shared with every family.";
  return `Shared with ${n} of ${households.length} families.`;
}
