import { api, jsonBody } from "../lib/api";
import { deviceId } from "./device";
import { applyManifest, listSaved } from "./saved";
import { batches } from "./rules";
import type { OfflineTracker } from "./tracker";
import type { Manifest } from "./types";

interface SyncAnswer {
  accepted: number;
  duplicates: number;
  rejected: { id: string; reason: string }[];
  manifest?: Manifest;
}

/**
 * Tells the server which books this device holds or is downloading, so it keeps allowing the ones a child has
 * outgrown. A failure (an older server has no such address) is ignored.
 */
async function reportSaved(userId: string, saving: string[]): Promise<void> {
  try {
    const slugs = [...new Set([...(await listSaved(userId)).map((s) => s.slug), ...saving])];
    await api("/api/offline/saved", jsonBody("PUT", { deviceId: deviceId(), slugs }));
  } catch {
    // the sync goes on
  }
}

/**
 * Sends the listening done offline (at most 500 events a request), asks for a fresh manifest with the last
 * request, and reconciles saved cards with it. Safe to call whenever: with nothing to send it only refreshes the
 * manifest. Returns the fresh manifest, or null when the server could not be reached. The saved books are
 * reported first, so the manifest already counts them; `saving` names the downloads under way.
 */
export async function syncOffline(tracker: OfflineTracker, onProgress?: (slug: string, bytes: number, total: number) => void, saving: () => string[] = () => []): Promise<Manifest | null> {
  await reportSaved(tracker.userId, saving());
  const events = tracker.pending();
  const groups = events.length ? batches(events) : [[]];
  let manifest: Manifest | null = null;
  for (let i = 0; i < groups.length; i++) {
    const last = i === groups.length - 1;
    const res = await api("/api/offline/sync", jsonBody("POST", { deviceId: deviceId(), events: groups[i], includeManifest: last }));
    if (!res.ok) return null;
    const answer: SyncAnswer = await res.json();
    // Rejected events will never be accepted, so they are dropped with the rest; one bad event must not block the queue.
    await tracker.done(groups[i].map((e) => e.id));
    if (last) manifest = answer.manifest ?? null;
  }
  if (events.length) tracker.forgetProgress();
  if (manifest) {
    await applyManifest(tracker.userId, manifest, (slug, p) => onProgress?.(slug, p.bytes, p.total));
    tracker.setManifest(manifest);
  }
  return manifest;
}
