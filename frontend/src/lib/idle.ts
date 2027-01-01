/** How long "More books" stays open without anyone touching the screen. */
export const MORE_BOOKS_IDLE_MS = 5 * 60 * 1000;

export interface IdleTimer {
  /** Something happened: start counting again. */
  poke: () => void;
  stop: () => void;
}

/** Calls `onIdle` once, `ms` after the last `poke` (or after starting). */
export function createIdleTimer(
  ms: number,
  onIdle: () => void,
  timers: { set: (fn: () => void, ms: number) => unknown; clear: (id: unknown) => void } = {
    set: (fn, delay) => setTimeout(fn, delay),
    clear: (id) => clearTimeout(id as ReturnType<typeof setTimeout>),
  },
): IdleTimer {
  let id: unknown;
  let done = false;
  const start = () => {
    if (id !== undefined) timers.clear(id);
    id = timers.set(() => {
      done = true;
      id = undefined;
      onIdle();
    }, ms);
  };
  start();
  return {
    poke: () => {
      if (!done) start();
    },
    stop: () => {
      done = true;
      if (id !== undefined) timers.clear(id);
      id = undefined;
    },
  };
}
