import { api } from "../lib/api";
import { idbDelete, idbGet, idbList, idbPut } from "./idb";
import type { Manifest, ManifestCard, SavedCard } from "./types";
import { reconcile } from "./rules";
import { safeFetch } from "./reachability";

/*
 * Cards saved in this browser. Audio and cover go into Cache Storage (`lantern-saved-<scope>`, which the
 * service worker serves, with byte ranges), the manifest of each card into IndexedDB. Everything is keyed by
 * account and household, so another profile on this browser never sees it. Browsers may clear this storage at any time.
 */

export const savedCacheName = (userId: string) => `lantern-saved-${userId}`;
const cardKey = (userId: string, slug: string) => `${userId}/${slug}`;

export interface SaveProgress {
  bytes: number;
  /** Total bytes when the server told us; 0 otherwise. */
  total: number;
}

export const cachesAvailable = () => typeof caches !== "undefined" && typeof indexedDB !== "undefined";

export async function listSaved(userId: string): Promise<SavedCard[]> {
  if (!cachesAvailable()) return [];
  const rows = await idbList<SavedCard>("cards", `${userId}/`);
  return rows.map((r) => r.value).sort((a, b) => a.card.title.localeCompare(b.card.title));
}

export async function loadManifest(userId: string): Promise<Manifest | null> {
  if (!cachesAvailable()) return null;
  return (await idbGet<Manifest>("manifests", userId)) ?? null;
}

export const storeManifest = (userId: string, manifest: Manifest) => idbPut("manifests", userId, manifest);

/** The distinct files of a card: its audio, once each, then the cover. */
export function filesOf(card: ManifestCard): string[] {
  const urls = [...new Set(card.files.map((f) => f.url).filter(Boolean))];
  if (!urls.length) urls.push(...new Set(card.tracks.map((t) => t.url).filter(Boolean)));
  if (card.coverUrl) urls.push(card.coverUrl);
  return urls;
}

/** Fetches a card's manifest, then each file into the cache, reporting bytes as they arrive. */
export async function saveCard(userId: string, slug: string, onProgress: (p: SaveProgress) => void, signal?: AbortSignal): Promise<SavedCard> {
  const res = await api(`/api/offline/cards/${encodeURIComponent(slug)}`, { signal });
  if (!res.ok) throw new Error(res.status === 404 ? "This book can't be saved for offline." : "Could not start the download. Try again.");
  const card: ManifestCard = await res.json();
  const urls = filesOf(card);
  const cache = await caches.open(savedCacheName(userId));
  const total = card.sizeBytes ?? 0;
  let done = 0;
  onProgress({ bytes: 0, total });
  try {
    for (const url of urls) {
      const file = await safeFetch(url, { credentials: "same-origin", signal });
      if (!file.ok || file.status === 206 || !file.body) throw new Error("A file could not be downloaded. Try again.");
      // One copy goes into the cache while the other is only counted, so a big file is never held in memory.
      const [forCache, forCount] = file.body.tee();
      const stored = cache.put(url, new Response(forCache, { status: 200, headers: file.headers }));
      // If counting fails first, nobody awaits this; keep it from becoming an unhandled rejection.
      stored.catch(() => {});
      const reader = forCount.getReader();
      for (;;) {
        const { done: end, value } = await reader.read();
        if (end) break;
        done += value.byteLength;
        onProgress({ bytes: done, total });
      }
      await stored;
    }
  } catch (err) {
    await Promise.all(urls.map((u) => cache.delete(u)));
    throw err;
  }
  const saved: SavedCard = { slug, version: card.version, savedAt: Date.now() / 1000, bytes: done, card };
  await idbPut("cards", cardKey(userId, slug), saved);
  return saved;
}

export async function removeCard(userId: string, slug: string): Promise<void> {
  const saved = await idbGet<SavedCard>("cards", cardKey(userId, slug));
  if (saved) {
    const cache = await caches.open(savedCacheName(userId));
    await Promise.all(filesOf(saved.card).map((u) => cache.delete(u)));
  }
  await idbDelete("cards", cardKey(userId, slug));
}

export async function removeAll(userId: string): Promise<void> {
  for (const s of await listSaved(userId)) await idbDelete("cards", cardKey(userId, s.slug));
  await caches.delete(savedCacheName(userId));
}

/** Whether every file of a saved card is still in the cache (the browser may have cleared it). */
export async function isIntact(userId: string, saved: SavedCard): Promise<boolean> {
  const cache = await caches.open(savedCacheName(userId));
  const hits = await Promise.all(filesOf(saved.card).map((u) => cache.match(u)));
  return hits.every(Boolean);
}

/**
 * After a sync: stores the fresh manifest, deletes cards the server no longer allows, and fetches again the
 * ones whose version changed. Returns the slugs that were fetched again.
 */
export async function applyManifest(userId: string, manifest: Manifest, onProgress?: (slug: string, p: SaveProgress) => void): Promise<string[]> {
  await storeManifest(userId, manifest);
  const saved = await listSaved(userId);
  // A browser that cleared the cache leaves a card with missing files: count it as gone, and fetch it again if still allowed.
  const intact: SavedCard[] = [];
  for (const s of saved) {
    if (await isIntact(userId, s)) intact.push(s);
    else await removeCard(userId, s.slug);
  }
  const local = Object.fromEntries(intact.map((s) => [s.slug, s.version]));
  const remote = Object.fromEntries(manifest.cards.map((c) => [c.slug, c.version]));
  const plan = reconcile(local, remote);
  for (const slug of plan.remove) await removeCard(userId, slug);
  const lost = saved.filter((s) => !intact.includes(s) && s.slug in remote).map((s) => s.slug);
  const again = [...new Set([...plan.redownload, ...lost])];
  for (const slug of again) {
    try {
      await saveCard(userId, slug, (p) => onProgress?.(slug, p));
    } catch {
      // The card stays removed; the person can save it again when they like.
    }
  }
  return again;
}

export interface StorageInfo {
  usage: number;
  quota: number;
  persisted: boolean;
}

export async function storageInfo(): Promise<StorageInfo> {
  const est = (await navigator.storage?.estimate?.().catch(() => null)) ?? {};
  const persisted = (await navigator.storage?.persisted?.().catch(() => false)) ?? false;
  return { usage: est.usage ?? 0, quota: est.quota ?? 0, persisted };
}

/** Asks the browser not to clear saved books when space runs low. It may say no. */
export async function requestPersistence(): Promise<boolean> {
  try {
    return (await navigator.storage?.persist?.()) ?? false;
  } catch {
    return false;
  }
}
