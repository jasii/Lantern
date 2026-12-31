import { useState } from "react";
import { toggleEpisode } from "../lib/podcasts";

export interface PickItem {
  id: string;
  title: string;
  /** The line under the title. */
  meta: string;
  /** Can't be had: greyed out and never ticked. */
  off?: boolean;
}

interface Props {
  coverUrl: string | null;
  title: string;
  author: string;
  items: PickItem[];
  /** Buttons that tick a ready-made set, shown before "Clear". */
  quick: { label: string; ids: string[] }[];
  /** The most that can be ticked. */
  max: number;
  fullMessage: string;
  /** The list's name, and what one entry is called. */
  label: string;
  noun: string;
  /** Said when the list itself was cut short, else "". */
  moreText: string;
  /** Entries shown before "Show more", and the length over which there is a filter. */
  page: number;
  filterOver: number;
  /** The bar's words for what is ticked. */
  summary: (picked: ReadonlySet<string>) => string;
  action: string;
  starting: boolean;
  /** Why the download did not start, or "". */
  problem: string;
  onGet: (ids: string[]) => void;
  /** Ticked when the list appears. */
  initial?: string[];
}

/** A list with a check box each, and the bar that gets the ticked ones: podcast episodes and YouTube videos. */
export function PickList({ coverUrl, title, author, items, quick, max, fullMessage, label, noun, moreText, page, filterOver, summary, action, starting, problem, onGet, initial = [] }: Props) {
  const [picked, setPicked] = useState<ReadonlySet<string>>(() => new Set(initial));
  const [filter, setFilter] = useState("");
  const [shown, setShown] = useState(page);
  const want = filter.trim().toLowerCase();
  const matching = want ? items.filter((i) => i.title.toLowerCase().includes(want)) : items;
  const full = picked.size >= max;

  return (
    <>
      <div className="panel cc-work-panel">
        <div className="cc-result">
          {coverUrl ? <img className="cc-result-cover" src={coverUrl} alt="" referrerPolicy="no-referrer" /> : <span className="cc-result-cover is-none" aria-hidden="true" />}
          <div className="cc-result-body">
            <h3 className="cc-result-title">{title}</h3>
            {author && <span className="cc-result-meta">{author}</span>}
          </div>
        </div>
        {items.length > 1 && (
          <div className="cc-making-actions cc-picks">
            {quick.map((q) => (
              <button key={q.label} type="button" className="back-btn" onClick={() => setPicked(new Set(q.ids))}>{q.label}</button>
            ))}
            <button type="button" className="back-btn" disabled={!picked.size} onClick={() => setPicked(new Set())}>Clear</button>
          </div>
        )}
        {items.length > filterOver && (
          <label className="cc-field cc-picks">
            <span className="cc-label">Filter {noun}s</span>
            <input type="search" className="adm-input" value={filter} onChange={(e) => (setFilter(e.target.value), setShown(page))} />
          </label>
        )}
        {moreText && <p className="cc-hint">{moreText}</p>}
        {matching.length === 0 && <p className="cc-empty" role="status">No {noun} matches.</p>}
        <ul className="cc-box" aria-label={label}>
          {matching.slice(0, shown).map((i) => {
            const on = picked.has(i.id);
            return (
              <li key={i.id}>
                <label className={`cc-row cc-episode${i.off ? " is-off" : ""}`}>
                  <input type="checkbox" checked={on} disabled={i.off || (!on && full)} aria-label={[i.title, i.meta].filter(Boolean).join(", ")} onChange={() => setPicked((p) => toggleEpisode(p, i.id, max))} />
                  <span className="cc-row-text">
                    <span className="cc-row-title">{i.title}</span>
                    <span className="cc-hint">{i.meta}</span>
                  </span>
                </label>
              </li>
            );
          })}
        </ul>
        {matching.length > shown && (
          <div className="cc-making-actions cc-picks">
            <button type="button" className="back-btn" onClick={() => setShown((n) => n + page)}>Show more</button>
          </div>
        )}
      </div>

      <div className="cc-bar" role="region" aria-label={`Selected ${noun}s`}>
        <div className="cc-bar-info" role="status">
          <strong>{summary(picked)}</strong>
        </div>
        <div className="cc-bar-act">
          {problem ? <p className="form-error" role="alert">{problem}</p> : full && <p className="cc-hint" role="status">{fullMessage}</p>}
          <button type="button" className="primary-btn" disabled={!picked.size || starting} onClick={() => onGet(items.filter((i) => picked.has(i.id)).map((i) => i.id))}>
            {starting ? "Starting…" : action}
          </button>
        </div>
      </div>
    </>
  );
}
