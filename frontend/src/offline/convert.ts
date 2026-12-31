import type { Card, Progress, Track } from "../lib/types";
import { offlineShelf } from "./rules";
import type { ManifestCard, OfflineRules } from "./types";

/** A saved card as the library shows it: tracks come from the manifest (chapters included). */
export function manifestToCard(m: ManifestCard, progress?: Progress | null, base?: Card): Card {
  const tracks: Track[] = m.tracks.map((t) => ({
    num: t.n,
    title: t.title,
    duration: t.duration,
    audioUrl: t.url,
    ...(typeof t.startSec === "number" ? { startSec: t.startSec } : {}),
    ...(typeof t.endSec === "number" ? { endSec: t.endSec } : {}),
  }));
  return {
    archiveName: m.title,
    archiveSize: m.sizeBytes ?? 0,
    downloadUrl: "",
    totalDuration: tracks.reduce((sum, t) => sum + t.duration, 0),
    ...base,
    slug: m.slug,
    coverUrl: m.coverUrl || base?.coverUrl,
    // Saved cards cache coverUrl in lantern-saved-*, not thumbUrl; clear any inherited online thumbUrl.
    thumbUrl: undefined,
    card: { ...base?.card, Title: m.title, Author: m.author, CardID: m.cardId },
    tracks,
    progress: progress ?? base?.progress ?? null,
  };
}

/** The newer of what the server last said and what was listened to offline. */
export function newerProgress(a: Progress | null | undefined, b: Progress | null | undefined): Progress | null {
  if (!a) return b ?? null;
  if (!b) return a;
  return (b.updated_at ?? 0) > (a.updated_at ?? 0) ? b : a;
}

/**
 * The library while offline: only saved books (with the details from the last online copy where there is one),
 * and for a child only what the rules allow, as the Android app does. `local` is progress made offline.
 */
export function offlineLibrary(
  online: Card[],
  saved: ManifestCard[],
  rules: OfflineRules | null,
  adult: boolean,
  local: Record<string, Progress> = {},
): Card[] {
  const known = new Map(online.map((c) => [c.slug, c]));
  const cards = saved.map((m) => {
    const base = known.get(m.slug);
    return manifestToCard(m, newerProgress(base?.progress, local[m.slug]), base);
  });
  return rules ? offlineShelf(cards, rules, adult) : cards;
}
