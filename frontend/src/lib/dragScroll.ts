/** A press that moves less than this is still a click. */
const SLOP = 5;

/**
 * Lets a mouse drag a sideways scroller, as a finger already can. The click that ends a drag is swallowed,
 * so letting go over a tab does not open it. Returns the way to take it off again.
 */
export function dragScroll(el: HTMLElement, view: Window = window): () => void {
  let press: { x: number; left: number; moved: boolean } | null = null;

  const down = (e: PointerEvent) => {
    if (e.pointerType !== "mouse" || e.button !== 0 || el.scrollWidth <= el.clientWidth) return;
    press = { x: e.clientX, left: el.scrollLeft, moved: false };
  };
  const move = (e: PointerEvent) => {
    if (!press) return;
    // The button was let go where this page could not see it.
    if (!(e.buttons & 1)) return end();
    const by = e.clientX - press.x;
    if (!press.moved && Math.abs(by) < SLOP) return;
    press.moved = true;
    el.toggleAttribute("data-dragging", true);
    el.scrollLeft = press.left - by;
  };
  const end = () => {
    if (press?.moved) {
      el.toggleAttribute("data-dragging", false);
      view.addEventListener("click", swallow, { capture: true });
      // The click comes right behind the release, when there is one at all.
      setTimeout(() => view.removeEventListener("click", swallow, { capture: true }));
    }
    press = null;
  };
  const swallow = (e: Event) => {
    e.preventDefault();
    e.stopPropagation();
  };
  // Links can be picked up and dragged away, which would end the scroll.
  const keep = (e: Event) => e.preventDefault();

  el.addEventListener("pointerdown", down);
  el.addEventListener("dragstart", keep);
  view.addEventListener("pointermove", move);
  view.addEventListener("pointerup", end);
  view.addEventListener("pointercancel", end);
  return () => {
    el.removeEventListener("pointerdown", down);
    el.removeEventListener("dragstart", keep);
    view.removeEventListener("pointermove", move);
    view.removeEventListener("pointerup", end);
    view.removeEventListener("pointercancel", end);
    el.toggleAttribute("data-dragging", false);
  };
}

/**
 * Lets a plain mouse wheel move a sideways scroller. At either end the wheel scrolls the page again.
 * Returns the way to take it off again.
 */
export function wheelScroll(el: HTMLElement): () => void {
  const wheel = (e: WheelEvent) => {
    // Sideways already, or a zoom.
    if (e.deltaX || !e.deltaY || e.shiftKey || e.ctrlKey) return;
    const max = el.scrollWidth - el.clientWidth;
    if (e.deltaY < 0 ? el.scrollLeft <= 1 : el.scrollLeft >= max - 1) return;
    e.preventDefault();
    // Some browsers count lines, not pixels.
    el.scrollLeft += e.deltaY * (e.deltaMode === 1 ? 24 : 1);
  };
  el.addEventListener("wheel", wheel, { passive: false });
  return () => el.removeEventListener("wheel", wheel);
}
