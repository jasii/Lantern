import { isInProgress, titleOf } from "./cards";
import type { Card } from "./types";

/** Cards for the kid shelf: only ones that can play, unfinished stories first, then A to Z. */
export function shelfCards(cards: Card[]): Card[] {
  return cards
    .filter((c) => c.tracks.length > 0)
    .sort((a, b) => Number(isInProgress(b)) - Number(isInProgress(a)) || titleOf(a).localeCompare(titleOf(b)));
}
