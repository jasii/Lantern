import type { Progress } from "../lib/types";
import { idbDelete, idbList, idbPut } from "./idb";
import { ListenRecorder } from "./recorder";
import { offlineVerdict, spansOf, type ListenSpan, type OfflineVerdict } from "./rules";
import { newId } from "./device";
import type { ListenEvent, Manifest } from "./types";

const progressKey = (userId: string) => `lantern_offline_progress_${userId}`;

export function loadLocalProgress(userId: string): Record<string, Progress> {
  try {
    return JSON.parse(localStorage.getItem(progressKey(userId)) || "{}");
  } catch {
    return {};
  }
}

export function clearLocalProgress(userId: string) {
  localStorage.removeItem(progressKey(userId));
}

/**
 * What the player needs while the server cannot be reached: whether this person may listen now (from the last
 * manifest and what was listened to since), and a record of the listening, kept in IndexedDB until it is synced.
 */
export class OfflineTracker {
  private recorder = new ListenRecorder(newId);
  private stored: ListenEvent[] = [];
  private manifest: Manifest | null = null;
  private progress: Record<string, Progress>;
  /** Events that could not be written to IndexedDB yet; they stay in memory and are tried again. */
  private unsaved = new Map<string, ListenEvent>();
  private warned = false;
  /** Called once when events cannot be stored in this browser. */
  onStorageError?: () => void;

  constructor(
    readonly userId: string,
    private adult: boolean,
  ) {
    this.progress = loadLocalProgress(userId);
  }

  async load() {
    const rows = await idbList<ListenEvent>("events", `${this.userId}/`);
    const onDisk = rows.map((r) => r.value);
    const known = new Set(onDisk.map((e) => e.id));
    // Events recorded before the load finished are kept.
    this.stored = [...onDisk, ...this.stored.filter((e) => !known.has(e.id))];
  }

  setManifest(manifest: Manifest | null) {
    this.manifest = manifest;
  }

  /** Listening done here and not yet synced, plus the chunk in progress. */
  spans(): ListenSpan[] {
    const open = this.recorder.openSpan();
    return [...spansOf(this.stored), ...(open ? [open] : [])];
  }

  verdict(nowSec = Date.now() / 1000): OfflineVerdict {
    if (this.adult) return { kind: "allowed" };
    // No manifest on this device means the rules are unknown, so a child waits for a connection.
    if (!this.manifest) return { kind: "expired" };
    return offlineVerdict(this.manifest.rules, this.manifest.validUntil, false, nowSec, this.spans());
  }

  /** Call every few seconds while the audio runs and the server cannot be reached. */
  tick(slug: string | null, track: number, positionSec: number, playing: boolean, trackSeconds: number, nowSec = Date.now() / 1000) {
    const closed = this.recorder.tick(slug, track, positionSec, playing, nowSec);
    if (slug) {
      this.progress[slug] = {
        track_num: track,
        position_sec: positionSec,
        total_sec: trackSeconds,
        updated_at: nowSec,
        is_finished: 0,
      };
      try {
        localStorage.setItem(progressKey(this.userId), JSON.stringify(this.progress));
      } catch {
        // storage full: the listening events still count
      }
    }
    this.keep(closed);
  }

  /** Closes the chunk in progress (on pause, a track change or leaving the page). */
  flush() {
    const e = this.recorder.flush();
    if (e) this.keep([e]);
  }

  localProgress(): Record<string, Progress> {
    return this.progress;
  }

  pending(): ListenEvent[] {
    this.flush();
    this.retryUnsaved();
    return [...this.stored];
  }

  /** Forgets events the server has taken. */
  async done(ids: string[]) {
    const gone = new Set(ids);
    this.stored = this.stored.filter((e) => !gone.has(e.id));
    ids.forEach((id) => this.unsaved.delete(id));
    await Promise.all(ids.map((id) => idbDelete("events", `${this.userId}/${id}`).catch(() => {})));
  }

  /** After a sync: the server now has the progress, so the local copy is dropped. */
  forgetProgress() {
    this.progress = {};
    clearLocalProgress(this.userId);
  }

  private keep(events: ListenEvent[]) {
    if (events.length) this.retryUnsaved();
    for (const e of events) {
      this.stored.push(e);
      this.persist(e);
    }
  }

  private persist(e: ListenEvent) {
    idbPut("events", `${this.userId}/${e.id}`, e)
      .then(() => this.unsaved.delete(e.id))
      .catch(() => {
        // Still counted from memory for this visit and for the next sync, but lost if the page closes first.
        this.unsaved.set(e.id, e);
        if (!this.warned) {
          this.warned = true;
          this.onStorageError?.();
        }
      });
  }

  private retryUnsaved() {
    for (const e of this.unsaved.values()) this.persist(e);
  }
}
