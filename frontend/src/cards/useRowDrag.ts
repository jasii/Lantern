import { useEffect, useLayoutEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import type { MoveKind } from "../lib/cardOrder";

export interface Dragging {
  /** The row in hand. */
  row: string;
  kind: MoveKind;
  over: { key: string; after: boolean } | null;
}

/**
 * How near the top or bottom of the window a drag scrolls the page, and how fast. A row picked up there scrolls only once
 * the pointer has gone SLOP towards that edge, or the page would run off while the row is carried the other way.
 */
const EDGE = 80;
const SLOP = 8;
const SPEED = 10;

/** What a list scrolls in: the dialog it sits in, else the window. */
const scrollerOf = (el: HTMLElement): HTMLElement | Window => el.closest("dialog") ?? window;

/**
 * Drags a row by its handle, with a mouse or a finger. The row follows the pointer while the list under it changes,
 * and the page (or the dialog around it) is scrolled so that nothing jumps when rows leave or come back. Rows carry `data-row` and, where
 * another can be dropped, `data-key`.
 */
export function useRowDrag(onDrop: (key: string, kind: MoveKind, over: { key: string; after: boolean }) => void) {
  const list = useRef<HTMLOListElement>(null);
  const [dragging, setDragging] = useState<Dragging | null>(null);
  const drop = useRef(onDrop);
  drop.current = onDrop;
  const stop = useRef(() => {});
  const follow = useRef(() => {});
  // A row and where on the screen it should still be once the list has been redrawn.
  const hold = useRef<{ el: HTMLElement; top: number } | null>(null);

  useLayoutEffect(() => {
    const held = hold.current;
    hold.current = null;
    if (held?.el.isConnected) {
      const transform = held.el.style.transform;
      held.el.style.transform = "";
      scrollerOf(held.el).scrollBy(0, held.el.getBoundingClientRect().top - held.top);
      held.el.style.transform = transform;
    }
    follow.current();
  });
  useEffect(() => () => stop.current(), []);

  const start = useRef((e: ReactPointerEvent<HTMLElement>, row: string, key: string, kind: MoveKind) => {
    const el = e.currentTarget.closest("li");
    if (e.button !== 0 || !el) return;
    // No text is selected on the way; the handle still takes focus, for the arrow keys.
    e.preventDefault();
    e.currentTarget.focus();
    const pointer = e.pointerId;
    const from = e.clientY;
    const grab = from - el.getBoundingClientRect().top;
    let y = from;
    let began = false;
    let over: Dragging["over"] = null;
    let frame = 0;
    const dialog = el.closest("dialog");
    const scroller = scrollerOf(el);
    const anchored = dialog ?? document.documentElement;

    const look = () => {
      let next: Dragging["over"] = null;
      for (const other of list.current?.querySelectorAll<HTMLElement>(":scope > li[data-key]") ?? []) {
        if (other === el || !other.getClientRects().length) continue;
        const box = other.getBoundingClientRect();
        const after = y > box.top + box.height / 2;
        next = { key: other.dataset.key!, after };
        if (!after) break;
      }
      if (next?.key === over?.key && next?.after === over?.after) return;
      over = next;
      setDragging({ row, kind, over });
    };
    const place = () => {
      el.style.transform = "";
      el.style.transform = `translateY(${y - grab - el.getBoundingClientRect().top}px)`;
    };
    const tick = () => {
      const box = dialog?.getBoundingClientRect();
      const top = box ? Math.max(box.top, 0) : 0;
      const bottom = box ? Math.min(box.bottom, window.innerHeight) : window.innerHeight;
      const by = y < top + EDGE && y < from - SLOP ? -SPEED : y > bottom - EDGE && y > from + SLOP ? SPEED : 0;
      if (by) {
        scroller.scrollBy(0, by);
        place();
        look();
      }
      frame = requestAnimationFrame(tick);
    };
    const move = (ev: PointerEvent) => {
      if (ev.pointerId !== pointer) return;
      y = ev.clientY;
      if (!began) {
        // A tap on the handle is not a drag.
        if (Math.abs(y - from) < 4) return;
        began = true;
        // The browser's own scroll anchoring would fight the holding above.
        anchored.style.overflowAnchor = "none";
        hold.current = { el, top: el.getBoundingClientRect().top };
        follow.current = place;
        frame = requestAnimationFrame(tick);
        setDragging({ row, kind, over });
        return;
      }
      place();
      look();
    };
    const end = (dropped: boolean) => {
      window.removeEventListener("pointermove", move);
      window.removeEventListener("pointerup", up);
      window.removeEventListener("pointercancel", cancel);
      window.removeEventListener("keydown", escape);
      cancelAnimationFrame(frame);
      stop.current = follow.current = () => {};
      if (!began) return;
      hold.current = { el, top: el.getBoundingClientRect().top };
      el.style.transform = "";
      anchored.style.overflowAnchor = "";
      setDragging(null);
      if (dropped && over) drop.current(key, kind, over);
    };
    const up = (ev: PointerEvent) => ev.pointerId === pointer && end(true);
    const cancel = (ev: PointerEvent) => ev.pointerId === pointer && end(false);
    const escape = (ev: KeyboardEvent) => {
      if (ev.key !== "Escape") return;
      // In a dialog, Escape puts the row back and leaves the dialog open.
      if (began && dialog) ev.preventDefault();
      end(false);
    };
    stop.current();
    stop.current = () => end(false);
    window.addEventListener("pointermove", move);
    window.addEventListener("pointerup", up);
    window.addEventListener("pointercancel", cancel);
    window.addEventListener("keydown", escape);
  }).current;

  return { list, dragging, start };
}
