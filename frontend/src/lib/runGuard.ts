/** Lets a slow request be ignored once it has been cancelled or replaced. */
export function createRunGuard() {
  let current = 0;
  return {
    /** Starts a run; any earlier run stops counting. */
    start: () => ++current,
    /** Whether this run is still the one that matters. */
    isCurrent: (run: number) => run === current,
    /** Drops whatever is running. */
    cancel: () => void ++current,
  };
}
