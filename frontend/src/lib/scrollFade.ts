/** Which edges of a sideways scroller have more to scroll to. */
export function fadeSides(scrollLeft: number, clientWidth: number, scrollWidth: number): { start: boolean; end: boolean } {
  const left = Math.abs(scrollLeft);
  return { start: left > 1, end: left + clientWidth < scrollWidth - 1 };
}
