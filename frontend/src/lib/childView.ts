import { shelfCards } from "./shelf";
import type { Card, User } from "./types";

/** What a signed-in person gets to see: the usual app, a child's curated shelf, or a single locked story. */
export type ChildView = { kind: "open" } | { kind: "shelf" } | { kind: "story"; slug: string | null };

/** A story lock wins over a curated shelf; adults and children without rules get the usual app. */
export function childView(user: Pick<User, "role" | "childRules">): ChildView {
  const rules = user.role === "kid" ? user.childRules : null;
  if (rules?.storyLock) return { kind: "story", slug: rules.storyLockSlug || null };
  if (rules?.curated) return { kind: "shelf" };
  return { kind: "open" };
}

/** A curated shelf keeps the order the parent chose (the server sends it that way); the usual kid shelf sorts. */
export function shelfList(cards: Card[], curated: boolean): Card[] {
  return curated ? cards.filter((c) => c.tracks.length > 0) : shelfCards(cards);
}

/** The one book a story-locked child sees, or null when it is not in the library (yet). */
export function storyCard(cards: Card[], slug: string | null): Card | null {
  return (slug && cards.find((c) => c.slug === slug && c.tracks.length > 0)) || null;
}

export const REFUSAL_MESSAGES: Record<string, string> = {
  "Locked to one audiobook": "This player is set to one story. Ask a grown-up to pick a different one.",
  "Not on your shelf": "That story isn't on your shelf. Ask a grown-up to add it.",
};

/** The friendly text for a server refusal about which books a child may play, or null for any other error. */
export function refusalMessage(detail: unknown): string | null {
  return typeof detail === "string" ? (REFUSAL_MESSAGES[detail] ?? null) : null;
}

/** Whether the `More books` view still shows a card as addable. */
export function canAddToShelf(card: Card): boolean {
  return card.onShelf === false;
}
