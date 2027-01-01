import { useEffect, useRef, useState, type ReactNode } from "react";

/** A long row draws this many items, and the same again each time the end comes near. */
const STEP = 24;

/** A titled row that scrolls sideways, with arrows when it does not all fit. */
export function Row<T>({ title, items, className = "", children }: { title: string; items: T[]; className?: string; children: (item: T) => ReactNode }) {
  const scroller = useRef<HTMLDivElement>(null);
  const [edges, setEdges] = useState({ start: true, end: false, fits: true });
  const [shown, setShown] = useState(STEP);
  const total = useRef(items.length);
  total.current = items.length;

  const measure = () => {
    const el = scroller.current;
    if (!el) return;
    const next = {
      start: el.scrollLeft < 4,
      end: el.scrollLeft + el.clientWidth >= el.scrollWidth - 4,
      fits: el.scrollWidth <= el.clientWidth + 4,
    };
    setEdges((old) => (old.start === next.start && old.end === next.end && old.fits === next.fits ? old : next));
    // A hidden row has no width and draws nothing more.
    if (el.clientWidth > 0 && el.scrollLeft + 3 * el.clientWidth >= el.scrollWidth) setShown((n) => (n < total.current ? n + STEP : n));
  };

  // Also fires when the row first becomes visible, and on window resize.
  useEffect(() => {
    const observer = new ResizeObserver(measure);
    observer.observe(scroller.current!);
    return () => observer.disconnect();
  }, []);
  useEffect(measure, [items.length, shown]);

  const scroll = (direction: number) =>
    scroller.current?.scrollBy({ left: direction * scroller.current.clientWidth, behavior: "smooth" });

  return (
    <section className="home-row">
      <div className="home-row-head">
        <h2 className="home-row-title">{title}</h2>
        <div className="row-arrows" hidden={edges.fits}>
          <button type="button" className="row-arrow" aria-label={`Previous cards in ${title}`} disabled={edges.start} onClick={() => scroll(-1)}>‹</button>
          <button type="button" className="row-arrow" aria-label={`Next cards in ${title}`} disabled={edges.end} onClick={() => scroll(1)}>›</button>
        </div>
      </div>
      <div ref={scroller} className={`home-row-scroll ${className}`.trim()} onScroll={measure}>
        {items.slice(0, shown).map(children)}
      </div>
    </section>
  );
}
