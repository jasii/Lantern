import type { ListenEvent } from "./types";

/** Cuts listening into chunks (at pause, stop, a track change or after `chunkSec`) as events to sync later. */
export class ListenRecorder {
  private open: { slug: string; track: number; startedAt: number; seconds: number; position: number; lastAt: number } | null = null;

  constructor(
    private newId: () => string,
    private chunkSec = 60,
  ) {}

  /** The start and length of the chunk in progress (not stored yet), for the daily-limit math. */
  openSpan(): { startedAt: number; seconds: number } | null {
    return this.open ? { startedAt: this.open.startedAt, seconds: this.open.seconds } : null;
  }

  /** Call every few seconds while the audio runs. Returns the events that closed on this tick. */
  tick(slug: string | null, track: number, positionSec: number, playing: boolean, nowSec: number): ListenEvent[] {
    const out: ListenEvent[] = [];
    if (!playing || !slug) {
      const e = this.flush();
      if (e) out.push(e);
      return out;
    }
    if (this.open && (this.open.slug !== slug || this.open.track !== track)) {
      const e = this.flush();
      if (e) out.push(e);
    }
    const cur = (this.open ??= { slug, track, startedAt: nowSec, seconds: 0, position: positionSec, lastAt: nowSec });
    cur.seconds += Math.min(Math.max(0, nowSec - cur.lastAt), 20);
    cur.lastAt = nowSec;
    cur.position = positionSec;
    if (cur.seconds >= this.chunkSec) {
      const e = this.flush();
      if (e) out.push(e);
    }
    return out;
  }

  /** Closes the chunk in progress (nothing when it holds under a second). */
  flush(): ListenEvent | null {
    const cur = this.open;
    this.open = null;
    if (!cur || cur.seconds < 1) return null;
    return { id: this.newId(), slug: cur.slug, track: cur.track, position: cur.position, seconds: cur.seconds, startedAt: cur.startedAt, endedAt: cur.lastAt };
  }
}
