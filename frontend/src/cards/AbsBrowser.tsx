import { useEffect, useRef, useState } from "react";
import { duration } from "../admin/format";
import { getJson } from "../lib/api";
import {
  allPicked,
  booksEmptyMessage,
  pageCount,
  pickable,
  toggleItem,
  togglePage,
  type AbsDetail,
  type AbsItem,
  type AbsItemPage,
  type AbsLibrary,
  type AbsSource,
  type AddedFilter,
  type Selection,
} from "../lib/absSources";
import { Pager } from "../library/Pager";
import { useCards } from "./context";

const PAGE_SIZE = 24;
const BASE = "/api/admin/abs-sources";
const SORTS: [string, string][] = [["title", "Title"], ["author", "Author"], ["added", "Newest in Audiobookshelf"], ["duration", "Length"]];

interface Props {
  sources: AbsSource[];
  onReview: (source: AbsSource, items: AbsItem[]) => void;
}

const booksText = (n: number) => `${n.toLocaleString()} ${n === 1 ? "book" : "books"}`;

/** Browse one Audiobookshelf library, tick books across pages, and go to the review step. */
export function AbsBrowser({ sources, onReview }: Props) {
  const { openCard } = useCards();
  const [sourceId, setSourceId] = useState(sources[0].id);
  const source = sources.find((s) => s.id === sourceId) ?? sources[0];
  const [libraries, setLibraries] = useState<AbsLibrary[] | null>(null);
  // The library is remembered with its server, so a stale one is never asked of a different server.
  const [chosen, setChosen] = useState({ source: "", id: "" });
  const libraryId = chosen.source === sourceId ? chosen.id : "";
  const [query, setQuery] = useState("");
  const [search, setSearch] = useState("");
  const [added, setAdded] = useState<AddedFilter>("all");
  const [sort, setSort] = useState("title");
  const [page, setPage] = useState(1);
  const [data, setData] = useState<AbsItemPage | null>(null);
  const [loading, setLoading] = useState(true);
  const [problem, setProblem] = useState("");
  const [openProblem, setOpenProblem] = useState("");
  const [selection, setSelection] = useState<Selection>(new Map());
  const [detail, setDetail] = useState<string | null>(null);

  // A new server means a new library list, and nothing picked on the old one carries over.
  useEffect(() => {
    let stale = false;
    setLibraries(null);
    setData(null);
    setProblem("");
    setSelection(new Map());
    setDetail(null);
    getJson<{ libraries: AbsLibrary[] }>(`${BASE}/${sourceId}/libraries`).then(
      (res) => {
        if (stale) return;
        setLibraries(res.libraries);
        setChosen({ source: sourceId, id: res.libraries[0]?.id ?? "" });
        if (!res.libraries.length) {
          setLoading(false);
          setProblem("This server has no audiobook libraries.");
        }
      },
      (err: Error) => {
        if (stale) return;
        setLibraries([]);
        setLoading(false);
        setProblem(err.message);
      },
    );
    return () => {
      stale = true;
    };
  }, [sourceId]);

  // A new library: a fresh start.
  useEffect(() => {
    setQuery("");
    setSearch("");
    setAdded("all");
    setSort("title");
    setPage(1);
    setData(null);
    setSelection(new Map());
    setDetail(null);
  }, [sourceId, libraryId]);

  // Typing waits a moment before searching.
  useEffect(() => {
    const t = setTimeout(() => {
      setSearch(query.trim());
      setPage(1);
    }, 350);
    return () => clearTimeout(t);
  }, [query]);

  useEffect(() => {
    if (!libraryId) return;
    let stale = false;
    const params = new URLSearchParams({ page: String(page), limit: String(PAGE_SIZE), sort, added });
    if (search) params.set("q", search);
    setLoading(true);
    getJson<AbsItemPage>(`${BASE}/${sourceId}/libraries/${libraryId}/items?${params}`).then(
      (res) => {
        if (stale) return;
        setData(res);
        setProblem("");
        setLoading(false);
      },
      (err: Error) => {
        if (stale) return;
        setProblem(err.message);
        setLoading(false);
      },
    );
    return () => {
      stale = true;
    };
  }, [sourceId, libraryId, page, search, added, sort]);

  const items = data?.items ?? [];
  const pages = data ? pageCount(data.total, data.limit) : 1;
  const picked = [...selection.values()];
  const firstLoad = loading && !data;

  const openAdded = (slug: string) => {
    setOpenProblem("");
    openCard(slug).catch((err: Error) => setOpenProblem(err.message));
  };

  return (
    <div className="cc-browser">
      <div className="cc-toolbar" role="group" aria-label="Find books">
        <label className="cc-field">
          <span className="cc-label">Server</span>
          <select className="select-input" value={sourceId} onChange={(e) => setSourceId(e.target.value)}>
            {sources.map((s) => (
              <option key={s.id} value={s.id}>{s.name}</option>
            ))}
          </select>
        </label>
        <label className="cc-field">
          <span className="cc-label">Library</span>
          <select className="select-input" value={libraryId} onChange={(e) => setChosen({ source: sourceId, id: e.target.value })} disabled={!libraries?.length}>
            {(libraries ?? []).map((l) => (
              <option key={l.id} value={l.id}>{l.name}</option>
            ))}
          </select>
        </label>
        <label className="cc-field cc-search">
          <span className="cc-label">Search</span>
          <input type="search" className="adm-input" placeholder="Title, author or series" value={query} onChange={(e) => setQuery(e.target.value)} />
        </label>
        <label className="cc-field">
          <span className="cc-label">{search ? "Sort (best match first)" : "Sort"}</span>
          <select className="select-input" value={sort} disabled={!!search} onChange={(e) => (setSort(e.target.value), setPage(1))}>
            {SORTS.map(([value, label]) => (
              <option key={value} value={value}>{label}</option>
            ))}
          </select>
        </label>
        <div className="cc-field">
          <span className="cc-label" id="cc-cards-filter">Cards</span>
          <div className="adm-seg" role="group" aria-labelledby="cc-cards-filter">
            <button type="button" aria-pressed={added === "all"} onClick={() => (setAdded("all"), setPage(1))}>All</button>
            <button type="button" aria-pressed={added === "new"} onClick={() => (setAdded("new"), setPage(1))}>Not yet added</button>
          </div>
        </div>
      </div>

      {problem && <p className="form-error" role="alert">{problem}</p>}
      {openProblem && <p className="form-error" role="alert">{openProblem}</p>}
      {data?.truncated && <p className="adm-sub" role="status">Showing the first 100 matches. Refine your search to narrow it down.</p>}
      {!problem && data && items.length === 0 && !loading && <p className="cc-empty" role="status">{booksEmptyMessage(search, added)}</p>}

      <ul className="cc-books" aria-busy={loading} aria-label="Books">
        {firstLoad && Array.from({ length: 8 }, (_, i) => <li key={i} className="cc-book is-skeleton" aria-hidden="true"><span className="cc-skel cc-skel-cover" /><span className="cc-skel cc-skel-line" /><span className="cc-skel cc-skel-line short" /></li>)}
        {items.map((item) => (
          <li key={item.id} className={`cc-book${selection.has(item.id) ? " is-picked" : ""}${item.added ? " is-added" : ""}${loading ? " is-stale" : ""}`}>
            <div className="cc-book-cover">
              <button type="button" className="cc-book-open" aria-label={`Details for ${item.title}`} onClick={() => setDetail(item.id)}>
                <img src={item.coverUrl} alt="" loading="lazy" />
              </button>
              {!item.added && (
                <label className="cc-pick">
                  <input type="checkbox" checked={selection.has(item.id)} aria-label={`Select ${item.title}`} onChange={(e) => setSelection(toggleItem(selection, item, e.target.checked))} />
                </label>
              )}
            </div>
            <div className="cc-book-body">
              <strong className="cc-book-title">{item.title}</strong>
              <span className="cc-book-author">{[item.author, item.series].filter(Boolean).join(" · ") || " "}</span>
              <span className="cc-book-time">{item.duration ? duration(item.duration) : " "}</span>
              {item.added && (
                <span className="cc-book-added">
                  <span className="cc-badge">Already added</span>
                  {item.cardSlug && (
                    <button type="button" className="adm-link" aria-label={`Open the card for ${item.title}`} onClick={() => openAdded(item.cardSlug as string)}>Open</button>
                  )}
                </span>
              )}
            </div>
          </li>
        ))}
      </ul>

      {data && <Pager page={page} pages={pages} total={data.total} noun="books" onChange={(p) => (setPage(p), window.scrollTo({ top: 0 }))} />}

      <div className="cc-bar" role="region" aria-label="Selected books">
        <div className="cc-bar-info">
          <p role="status"><strong>{picked.length}</strong> selected</p>
          <label className="adm-check cc-bar-check">
            <input type="checkbox" checked={allPicked(selection, items)} disabled={pickable(items).length === 0} onChange={() => setSelection(togglePage(selection, items))} />
            <span>Select all on this page</span>
          </label>
          {picked.length > 0 && <button type="button" className="adm-link" onClick={() => setSelection(new Map())}>Clear</button>}
        </div>
        <div className="cc-bar-act">
          {picked.length === 0 && <p className="cc-hint">Tick the books to turn into cards.</p>}
          <button type="button" className="primary-btn" disabled={picked.length === 0} onClick={() => onReview(source, picked)}>
            Review and import{picked.length ? ` (${booksText(picked.length)})` : ""}
          </button>
        </div>
      </div>

      {detail && <DetailDialog key={detail} sourceId={sourceId} itemId={detail} onClose={() => setDetail(null)} />}
    </div>
  );
}

function DetailDialog({ sourceId, itemId, onClose }: { sourceId: string; itemId: string; onClose: () => void }) {
  const ref = useRef<HTMLDialogElement>(null);
  const [detail, setDetail] = useState<AbsDetail | null>(null);
  const [error, setError] = useState("");

  useEffect(() => ref.current?.showModal(), []);
  useEffect(() => {
    let stale = false;
    getJson<AbsDetail>(`${BASE}/${sourceId}/items/${itemId}`).then(
      (res) => !stale && setDetail(res),
      (err: Error) => !stale && setError(err.message),
    );
    return () => {
      stale = true;
    };
  }, [sourceId, itemId]);

  const chapters = detail ? detail.chapters.length : 0;
  const parts = detail ? detail.tracks.length : 0;

  return (
    <dialog ref={ref} className="panel adm-dialog cc-detail" aria-labelledby="cc-detail-title" onClose={onClose} onClick={(e) => e.target === ref.current && ref.current?.close()}>
      <h2 id="cc-detail-title">{detail?.title ?? "Book details"}</h2>
      {error && <p className="form-error" role="alert">{error}</p>}
      {!detail && !error && <p className="adm-sub" role="status">Loading…</p>}
      {detail && (
        <>
          <div className="cc-detail-top">
            <img className="cc-detail-cover" src={detail.coverUrl} alt="" />
            <div>
              {detail.subtitle && <p className="adm-sub">{detail.subtitle}</p>}
              <p className="adm-sub">
                {[detail.authors.join(", "), detail.narrators.length ? `Read by ${detail.narrators.join(", ")}` : "", detail.series.map((s) => (s.sequence ? `${s.name} #${s.sequence}` : s.name)).join(", "), detail.year].filter(Boolean).join(" · ")}
              </p>
              <p className="adm-sub">
                {duration(detail.duration)} · {chapters ? `${chapters} ${chapters === 1 ? "chapter" : "chapters"}` : `${parts} ${parts === 1 ? "part" : "parts"}`}
                {detail.added && " · Already added"}
              </p>
              {detail.genres.length > 0 && <p className="adm-sub">{detail.genres.join(", ")}</p>}
            </div>
          </div>
          {detail.description && <p className="abs-desc">{detail.description}</p>}
          {(chapters > 0 || parts > 0) && (
            <ol className="abs-chapters">
              {chapters > 0
                ? detail.chapters.map((c, i) => (
                    <li key={i}>
                      <span>{c.title}</span>
                      <span className="adm-sub">{duration(c.end - c.start)}</span>
                    </li>
                  ))
                : detail.tracks.map((t) => (
                    <li key={t.index}>
                      <span>{t.title}</span>
                      <span className="adm-sub">{duration(t.duration)}</span>
                    </li>
                  ))}
            </ol>
          )}
        </>
      )}
      <div className="modal-actions">
        <button type="button" className="back-btn" autoFocus onClick={() => ref.current?.close()}>Close</button>
      </div>
    </dialog>
  );
}
