import { Fragment } from "react";

interface Props {
  page: number;
  pages: number;
  total: number;
  onChange: (page: number) => void;
  /** What the pages hold, for the count and the landmark name. */
  noun?: string;
}

export function Pager({ page, pages, total, onChange, noun = "cards" }: Props) {
  if (pages <= 1) return null;
  const shown = [...new Set([1, page - 1, page, page + 1, pages])].filter((n) => n >= 1 && n <= pages).sort((a, b) => a - b);

  return (
    <nav className="pager" aria-label={`${noun.charAt(0).toUpperCase()}${noun.slice(1)} pages`}>
      <button type="button" className="pager-btn" aria-label="Previous page" disabled={page === 1} onClick={() => onChange(page - 1)}>‹ Prev</button>
      {shown.map((n, i) => (
        <Fragment key={n}>
          {n - (shown[i - 1] ?? 0) > 1 && <span className="pager-gap">…</span>}
          <button type="button" className={`pager-btn${n === page ? " active" : ""}`} aria-label={`Page ${n}`} aria-current={n === page ? "page" : undefined} onClick={() => onChange(n)}>
            {n}
          </button>
        </Fragment>
      ))}
      <button type="button" className="pager-btn" aria-label="Next page" disabled={page === pages} onClick={() => onChange(page + 1)}>Next ›</button>
      <span className="pager-info">{total} {noun}</span>
    </nav>
  );
}
