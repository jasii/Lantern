import { sendJson } from "./api";
import type { Card, Track } from "./types";

/** The details a server admin can edit on a card, as the form holds them. */
export interface CardDraft {
  title: string;
  author: string;
  category: string;
  age: string;
  language: string;
  description: string;
}

export const DRAFT_KEYS = ["title", "author", "category", "age", "language", "description"] as const;

/** The form's starting values: what the card shows now. */
export function draftOf(card: Card): CardDraft {
  const meta = card.card;
  return {
    title: meta?.Title ?? "",
    author: meta?.Author ?? "",
    category: meta?.Category ?? "",
    age: meta?.AgeRange ?? "",
    language: meta?.Languages ?? "",
    description: meta?.Description ?? "",
  };
}

/** Only the fields that changed, trimmed. Empty when nothing changed. */
export function editBody(before: CardDraft, after: CardDraft): Partial<CardDraft> {
  const body: Partial<CardDraft> = {};
  for (const key of DRAFT_KEYS) {
    const next = after[key].trim();
    if (next !== before[key].trim()) body[key] = next;
  }
  return body;
}

/** Why the draft can't be saved, or "" when it can. */
export const draftProblem = (draft: CardDraft): string => (draft.title.trim() ? "" : "The title can't be empty.");

/** Saves the changed fields; resolves with the card's new details, or null when there was nothing to save.
 * `onCard` gets the whole card from the server's answer. */
export async function saveCardDetails(slug: string, before: CardDraft, after: CardDraft, onCard?: (card: Card) => void): Promise<Card["card"] | null> {
  const body = editBody(before, after);
  if (Object.keys(body).length === 0) return null;
  const out = await sendJson<{ card: Card }>(`/api/admin/cards/${encodeURIComponent(slug)}`, "PATCH", body);
  onCard?.(out.card);
  return out.card.card ?? {};
}

/** Track titles as the form holds them: displayed track number -> the title in its box. */
export type TrackDraft = Record<number, string>;

/** The form's starting titles: what each track shows now, renamed or not. */
export function trackDraftOf(card: Card): TrackDraft {
  const draft: TrackDraft = {};
  for (const t of card.tracks) draft[t.num] = t.title;
  return draft;
}

/** Only the tracks whose title changed, trimmed, as the server wants them. "" puts a renamed track back to its own title,
 * which is what an empty box or the original typed back means. Empty when nothing changed. */
export function trackTitleChanges(card: Card, draft: TrackDraft): Record<string, string> {
  const body: Record<string, string> = {};
  for (const t of card.tracks) {
    const next = (draft[t.num] ?? t.title).trim();
    if (!next || next === (t.originalTitle ?? t.title).trim()) {
      if (t.originalTitle !== undefined) body[String(t.num)] = "";
    } else if (next !== t.title.trim()) body[String(t.num)] = next;
  }
  return body;
}

/** Whether a track's title box holds something other than the track's own title. */
export const canResetTitle = (track: Track, typed: string): boolean => typed !== (track.originalTitle ?? track.title);

/** Whether an admin's icon can be taken off: Audiobookshelf cards then show the number icon, other cards their own. */
export const canRemoveIcon = (card: Card, track: Track): boolean => (card.source === "audiobookshelf" ? !track.iconDefault : !!track.iconChosen);

/** Saves renamed tracks; resolves with the card as the server now shows it, or null when nothing changed. */
export async function saveTrackTitles(card: Card, draft: TrackDraft): Promise<Card | null> {
  const titles = trackTitleChanges(card, draft);
  if (Object.keys(titles).length === 0) return null;
  const out = await sendJson<{ card: Card }>(`/api/admin/cards/${encodeURIComponent(card.slug)}/tracks/titles`, "PUT", { titles });
  return out.card;
}

/** An Audiobookshelf book or a card made in Lantern: its tracks can be put in another order. */
const movable = (card: Card) => card.source === "audiobookshelf" || !!card.card?.CardID?.startsWith("lnt");
export const canRearrange = (card: Card): boolean => card.tracks.length >= 2 && movable(card);
/** An original card with tracks to move: a copy of it can be rearranged. */
export const mustDuplicateToRearrange = (card: Card): boolean => card.tracks.length >= 2 && !movable(card);

/** Whether `order` (track numbers as the server knows them) differs from the saved one. */
export const orderChanged = (order: readonly number[]): boolean => order.some((num, i) => num !== i + 1);

/** Saves the new order; `changedAt` is when the card's order last changed, as this form saw it. */
export async function saveTrackOrder(slug: string, order: readonly number[], changedAt: string | number | undefined): Promise<Card> {
  const out = await sendJson<{ card: Card }>(`/api/admin/cards/${encodeURIComponent(slug)}/tracks/order`, "PUT", { order, changedAt: Number(changedAt) || null });
  return out.card;
}

export interface CardFacets {
  categories: string[];
  languages: string[];
}
