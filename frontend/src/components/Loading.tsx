/** Holds the place of a section that is still loading. It fades in late, so quick answers never flash it. */
export function Loading() {
  return <p className="loading-note" role="status">Loading…</p>;
}
