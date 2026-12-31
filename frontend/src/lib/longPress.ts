export const LONG_PRESS_MS = 1500;

export interface LongPress {
  /** Start timing a press. */
  start: () => void;
  /** The press ended or moved away. */
  cancel: () => void;
  /** True once, right after a long press fired, so the click that follows can be ignored. */
  consumeFired: () => boolean;
  /** Forget a fired press whose click never came (for example, before a keyboard activation). */
  reset: () => void;
}

/** Calls onLong when a press is held for `ms`. */
export function createLongPress(onLong: () => void, ms = LONG_PRESS_MS): LongPress {
  let timer: ReturnType<typeof setTimeout> | undefined;
  let fired = false;
  const cancel = () => {
    clearTimeout(timer);
    timer = undefined;
  };
  return {
    start() {
      cancel();
      fired = false;
      timer = setTimeout(() => {
        timer = undefined;
        fired = true;
        onLong();
      }, ms);
    },
    cancel,
    reset() {
      fired = false;
    },
    consumeFired() {
      const was = fired;
      fired = false;
      return was;
    },
  };
}
