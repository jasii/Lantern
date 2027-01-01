import type { MissingDetails } from "./types";

export interface DetailsSuggestion {
  slug: string;
  category?: string;
  language?: string;
  reason: string;
}
export interface SuggestReply {
  suggestions: DetailsSuggestion[];
  asked: number;
  total: number;
}
/** What the admin (or the AI) picked for one card, not saved yet. */
export interface Pick {
  category?: string;
  language?: string;
  reason?: string;
}
export type Picks = Record<string, Pick>;

/** The categories a card can be given: the usual ones and any the library already uses. */
export const categoryChoices = (used: string[]): string[] =>
  [...new Set(["activities", "music", "stories", ...used])].filter((name) => name !== "uncategorized").sort();

/** Only the missing details that now have a value; null when there is nothing to save. */
export function pickBody(card: MissingDetails, pick: Pick | undefined): { category?: string; language?: string } | null {
  const body: { category?: string; language?: string } = {};
  if (!card.category && pick?.category) body.category = pick.category;
  if (!card.language && pick?.language) body.language = pick.language;
  return Object.keys(body).length ? body : null;
}

/** Fills in the AI's answers. A value the admin already picked stays. */
export function mergeSuggestions(picks: Picks, suggestions: DetailsSuggestion[]): Picks {
  const next = { ...picks };
  for (const { slug, category, language, reason } of suggestions) {
    const mine = next[slug];
    next[slug] = { category: mine?.category || category, language: mine?.language || language, reason };
  }
  return next;
}

/** The line shown after asking the AI. */
export function suggestStatus({ suggestions, asked, total }: SuggestReply): string {
  const found = suggestions.length
    ? `Filled in ${suggestions.length} of ${asked}. Check them, then save.`
    : "The AI wasn't sure about any of these.";
  return total > asked ? `${found} ${total - asked} more to ask about after these.` : found;
}
