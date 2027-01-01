import { useEffect, useRef, useState, type HTMLAttributes } from "react";
import { dragScroll, wheelScroll } from "../lib/dragScroll";
import { fadeSides } from "../lib/scrollFade";

/** How much of each end the arrow and the fade beside it cover; `.chip-strip` in the stylesheet uses the same. */
const COVERED = 64;

interface Props extends HTMLAttributes<HTMLElement> {
  as?: "div" | "nav";
  /** Changes when another chip is chosen or the strip is shown again: the chosen chip (`.active`) is then brought into view. */
  selected: string;
}

/** A row of chips that scrolls sideways when it does not all fit: with the arrows at its ends, the mouse wheel, a drag or a swipe. */
export function ChipStrip({ as: Tag = "div", selected, children, ...rest }: Props) {
  const wrap = useRef<HTMLDivElement>(null);
  const [more, setMore] = useState({ start: false, end: false });
  const scroller = () => wrap.current!.firstElementChild as HTMLElement;

  const measure = () => {
    const el = scroller();
    const next = fadeSides(el.scrollLeft, el.clientWidth, el.scrollWidth);
    setMore((old) => (old.start === next.start && old.end === next.end ? old : next));
  };

  useEffect(() => {
    const el = scroller();
    // Also fires when a hidden strip is shown.
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    const offDrag = dragScroll(el);
    const offWheel = wheelScroll(el);
    return () => {
      observer.disconnect();
      offDrag();
      offWheel();
    };
  }, []);
  // The chips themselves can change with any render.
  useEffect(measure);

  // Only the strip scrolls, never the page.
  useEffect(() => {
    const el = scroller();
    const chip = el.querySelector<HTMLElement>(".chip-btn.active");
    if (!chip || !el.clientWidth) return;
    const box = el.getBoundingClientRect();
    const at = chip.getBoundingClientRect();
    if (at.left < box.left + COVERED || at.right > box.right - COVERED) {
      el.scrollBy({ left: (at.left + at.right - box.left - box.right) / 2, behavior: "smooth" });
    }
  }, [selected]);

  const page = (direction: number) => {
    const el = scroller();
    el.scrollBy({ left: direction * Math.max(80, el.clientWidth - 2 * COVERED), behavior: "smooth" });
  };

  // The arrows are for a pointer: the keyboard moves from chip to chip, and the strip follows.
  const arrow = (side: "start" | "end") =>
    more[side] && (
      <button type="button" className={`strip-arrow strip-${side}`} tabIndex={-1} aria-hidden="true" onClick={() => page(side === "start" ? -1 : 1)}>
        {side === "start" ? "‹" : "›"}
      </button>
    );

  return (
    <div className="chip-strip" ref={wrap}>
      <Tag {...rest} data-fade-start={more.start || undefined} data-fade-end={more.end || undefined} onScroll={measure}>
        {children}
      </Tag>
      {arrow("start")}
      {arrow("end")}
    </div>
  );
}
