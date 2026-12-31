/** Sleep timer maths and ticking. No React or DOM in here, so it can be tested with fake timers. */

export const SLEEP_MINUTES = [15, 30, 45] as const;
export const FADE_MS = 60_000;
const TICK_MS = 250;

/** What the timer counts down to: a number of minutes, or the end of the story. */
export type SleepChoice = number | "story";

/** Volume multiplier: 1 until the last `fadeMs`, then falling in a straight line to 0. */
export function fadeFactor(remainingMs: number, fadeMs = FADE_MS): number {
  if (remainingMs <= 0) return 0;
  if (remainingMs >= fadeMs) return 1;
  return remainingMs / fadeMs;
}

/** The real volume to give the audio element: the chosen volume (already capped by the account) times the fade. */
export function fadedVolume(percent: number, factor: number): number {
  return Math.max(0, Math.min(1, (percent / 100) * factor));
}

/** Time left on the card: the rest of this track plus every later track, at the current speed. */
export function storyRemainingMs(trackSeconds: number[], index: number, currentTime: number, rate = 1): number {
  const speed = rate > 0 ? rate : 1;
  const here = Math.max(0, (trackSeconds[index] ?? 0) - currentTime);
  const later = trackSeconds.slice(index + 1).reduce((sum, s) => sum + s, 0);
  return Math.round(((here + later) / speed) * 1000);
}

/** "12:05" for the time left, rounded up so it never shows 0:00 while still running. */
export function formatLeft(ms: number): string {
  const total = Math.max(0, Math.ceil(ms / 1000));
  const minutes = Math.floor(total / 60);
  const seconds = total % 60;
  return `${minutes}:${String(seconds).padStart(2, "0")}`;
}

export interface SleepTick {
  remainingMs: number;
  factor: number;
}

interface Options {
  /** Milliseconds left right now. Called on every tick. */
  remaining: () => number;
  onTick: (tick: SleepTick) => void;
  onEnd: () => void;
  fadeMs?: number;
}

/** Ticks until `remaining()` reaches 0, then calls onEnd once. Returns a function that cancels without calling onEnd. */
export function startSleepTimer({ remaining, onTick, onEnd, fadeMs = FADE_MS }: Options): () => void {
  let done = false;
  const tick = () => {
    if (done) return;
    const left = remaining();
    onTick({ remainingMs: Math.max(0, left), factor: fadeFactor(left, fadeMs) });
    if (left <= 0) {
      done = true;
      clearInterval(id);
      onEnd();
    }
  };
  const id = setInterval(tick, TICK_MS);
  tick();
  return () => {
    done = true;
    clearInterval(id);
  };
}

/** Remaining time for a fixed number of minutes, from a start time. */
export function minutesRemaining(startedAt: number, minutes: number, now: number): number {
  return startedAt + minutes * 60_000 - now;
}
