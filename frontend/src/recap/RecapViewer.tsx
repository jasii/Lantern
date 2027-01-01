import { useEffect, useRef, useState, type MouseEvent } from "react";
import type { Slide } from "./useRecap";

export default function RecapViewer({ slides, onClose }: { slides: Slide[]; onClose: () => void }) {
  const [index, setIndex] = useState(0);
  const nextButton = useRef<HTMLButtonElement>(null);
  const last = index === slides.length - 1;

  const go = (delta: number) => {
    if (index + delta >= slides.length) onClose();
    else setIndex(Math.max(0, index + delta));
  };
  const keys = useRef({ go, onClose });
  keys.current = { go, onClose };

  useEffect(() => {
    const previousFocus = document.activeElement as HTMLElement | null;
    document.body.classList.add("recap-open");
    nextButton.current?.focus();
    const onKey = (e: KeyboardEvent) => {
      const action = {
        Escape: () => keys.current.onClose(),
        ArrowRight: () => keys.current.go(1),
        ArrowLeft: () => keys.current.go(-1),
      }[e.key];
      if (!action) return;
      e.preventDefault();
      action();
    };
    document.addEventListener("keydown", onKey);
    return () => {
      document.removeEventListener("keydown", onKey);
      document.body.classList.remove("recap-open");
      previousFocus?.focus?.();
    };
  }, []);

  // Tapping the left third of a slide goes back, the rest goes forward; outside the stage closes.
  const onClick = (e: MouseEvent<HTMLDivElement>) => {
    const target = e.target as HTMLElement;
    if (!target.closest(".recap-stage")) return onClose();
    if (!target.closest(".recap-slides")) return;
    const box = e.currentTarget.getBoundingClientRect();
    go(e.clientX < box.left + box.width / 3 ? -1 : 1);
  };

  return (
    <div className="recap-viewer" role="dialog" aria-modal="true" aria-label="Lantern Recap" data-slide={slides[index].id} onClick={onClick}>
      <div className="recap-stage">
        <div className="recap-dots">
          {slides.map((s, i) => (
            <span key={s.id} className={`recap-dot${i <= index ? " done" : ""}`} />
          ))}
        </div>
        <button type="button" className="recap-close" aria-label="Close Recap" onClick={onClose}>&times;</button>
        <div className="recap-slides" aria-live="polite">
          {slides.map((s, i) => (
            <section key={s.id} className={`recap-slide recap-slide-${s.id}${i === index ? " active" : ""}`} aria-hidden={i !== index}>
              <p className="recap-title">{s.title}</p>
              <h2 className={`recap-big${String(s.big).length > 14 ? " recap-big-long" : ""}`}>{s.big}</h2>
              <p className="recap-sub">{s.sub}</p>
              {!!s.books?.length && (
                <ol className="recap-books">
                  {s.books.map((b, n) => (
                    <li className="recap-book" key={n}>
                      <span className="recap-book-rank">{n + 1}</span>
                      {b.cover ? <img src={b.cover} alt="" loading="lazy" /> : <span className="recap-book-blank" aria-hidden="true" />}
                      <span className="recap-book-text">
                        <strong>{b.title}</strong>
                        <small>{b.author ? `${b.author} · ` : ""}{b.minutes} min</small>
                      </span>
                    </li>
                  ))}
                </ol>
              )}
              {!!s.facts?.length && (
                <ul className="recap-facts">
                  {s.facts.map((f) => (
                    <li key={f}>{f}</li>
                  ))}
                </ul>
              )}
              <p className="recap-line">{s.line}</p>
            </section>
          ))}
        </div>
        <div className="recap-nav">
          <button type="button" className="recap-back" disabled={index === 0} onClick={() => go(-1)}>Back</button>
          <button ref={nextButton} type="button" className="recap-next" onClick={() => go(1)}>{last ? "Done" : "Next"}</button>
        </div>
      </div>
    </div>
  );
}
