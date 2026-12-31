import { useEffect, useRef, type ElementType, type MouseEventHandler } from "react";
import { useScrollTitles } from "../lib/scrollTitles";

const START_DELAY_MS = 1000;
const SPEED_PX_PER_SEC = 40;

interface Props {
  as?: ElementType;
  className?: string;
  children: string | undefined;
  onClick?: MouseEventHandler;
}

/**
 * One line that ends in an ellipsis. A second after it scrolls into view, a line that is too long
 * scrolls to its end so it can be read, pauses, returns to the start and repeats; out of view it
 * goes back to the start and stops.
 */
export function ScrollText({ as: Tag = "span", className, children, onClick }: Props) {
  const ref = useRef<HTMLElement>(null);
  const scroll = useScrollTitles();

  useEffect(() => {
    const el = ref.current;
    if (!el || !scroll) return;
    let timer = 0;
    let frame = 0;

    const reset = () => {
      window.clearTimeout(timer);
      cancelAnimationFrame(frame);
      el.scrollLeft = 0;
      el.classList.remove("scrolling");
    };

    const run = () => {
      const distance = el.scrollWidth - el.clientWidth;
      if (distance <= 1) return;
      el.classList.add("scrolling"); // drops the ellipsis while moving
      const start = performance.now();
      const step = (now: number) => {
        // Compare the target, not scrollLeft: screen scaling can leave that a fraction short of the end.
        const position = ((now - start) / 1000) * SPEED_PX_PER_SEC;
        el.scrollLeft = position;
        if (position < distance) {
          frame = requestAnimationFrame(step);
        } else {
          // Rest at the end, then go back to the start and run again while still in view.
          timer = window.setTimeout(() => {
            el.scrollLeft = 0;
            el.classList.remove("scrolling");
            timer = window.setTimeout(run, START_DELAY_MS);
          }, START_DELAY_MS);
        }
      };
      frame = requestAnimationFrame(step);
    };

    const observer = new IntersectionObserver(
      ([entry]) => {
        reset();
        if (entry.isIntersecting) timer = window.setTimeout(run, START_DELAY_MS);
      },
      { threshold: 0.6 },
    );
    observer.observe(el);
    return () => {
      observer.disconnect();
      reset();
    };
  }, [children, scroll]);

  return (
    <Tag ref={ref} className={className} onClick={onClick}>
      {children}
    </Tag>
  );
}
