import { useEffect, useState } from "react";
import { api, jsonBody } from "../lib/api";
import type { DraftPrefill } from "../lib/cardJobs";
import { importProblem, IMPORT_URL, resultMeta, searchEmptyMessage, searchProblem, searchUrl, SOURCE_LIST, sourceName, type SourceId, type SourcePage, type SourceResult } from "../lib/sources";
import { PageHead } from "./bits";
import { ImportJob } from "./ImportJob";

interface Props {
  active: boolean;
  /** The audio is downloaded: open it on the Create page. */
  onReview: (draftId: string, prefill: DraftPrefill) => void;
}

const errorDetail = async (res: Response) => {
  const data = await res.json().catch(() => ({}));
  return typeof data?.detail === "string" ? data.detail : "";
};

/** Free sources: search LibriVox or the Internet Archive, make a card from a result. */
export function SourcesView({ active, onReview }: Props) {
  const [source, setSource] = useState<SourceId>("librivox");
  const [query, setQuery] = useState("");
  const [search, setSearch] = useState("");
  const [page, setPage] = useState(1);
  const [data, setData] = useState<SourcePage | null>(null);
  const [loading, setLoading] = useState(false);
  const [problem, setProblem] = useState("");
  const [retry, setRetry] = useState(0);
  const [making, setMaking] = useState<{ id: string; title: string } | null>(null);
  const [jobId, setJobId] = useState<string | null>(null);
  const [startProblem, setStartProblem] = useState("");
  const [starting, setStarting] = useState("");

  useEffect(() => {
    const t = setTimeout(() => {
      setSearch(query.trim());
      setPage(1);
    }, 350);
    return () => clearTimeout(t);
  }, [query]);

  useEffect(() => {
    if (!search) {
      setData(null);
      setProblem("");
      setLoading(false);
      return;
    }
    let stale = false;
    setLoading(true);
    setProblem("");
    api(searchUrl(source, search, page)).then(
      async (res) => {
        if (stale) return;
        if (!res.ok) {
          setProblem(searchProblem(source, res.status, await errorDetail(res)));
          setData(null);
        } else {
          setData((await res.json()) as SourcePage);
        }
        if (!stale) setLoading(false);
      },
      () => {
        if (stale) return;
        setProblem(searchProblem(source, 0));
        setData(null);
        setLoading(false);
      },
    );
    return () => {
      stale = true;
    };
  }, [source, search, page, retry]);

  // Leaving the page stops watching; the Cards start screen lists the job and offers the review.
  useEffect(() => {
    if (!active) setJobId(null);
  }, [active]);

  const make = async (result: SourceResult) => {
    setStarting(result.id);
    setStartProblem("");
    try {
      const res = await api(IMPORT_URL, jsonBody("POST", { source: result.source, id: result.id }));
      if (!res.ok) {
        setStartProblem(importProblem(res.status, await errorDetail(res)));
      } else {
        setJobId(((await res.json()) as { jobId: string }).jobId);
        setMaking({ id: result.id, title: result.title });
      }
    } catch {
      setStartProblem(importProblem(0));
    }
    setStarting("");
  };

  const pickSource = (next: SourceId) => {
    setSource(next);
    setPage(1);
    setData(null);
  };

  if (jobId && making) {
    return (
      <div className="cc-sources">
        <PageHead title="Free stories" />
        <ImportJob
          key={jobId}
          jobId={jobId}
          title={making.title}
          active={active}
          onReview={onReview}
          onRetried={setJobId}
          onDone={() => (setJobId(null), setMaking(null))}
        />
      </div>
    );
  }

  const results = data?.results ?? [];
  return (
    <div className="cc-sources">
      <PageHead title="Free stories">
        Find free audio and turn it into a card.
      </PageHead>
      <p className="cc-hint cc-quiet">Both sources hold public-domain or openly licensed audio.</p>

      <div className="panel cc-work-panel">
        <div className="cc-toolbar cc-src-bar" role="search">
          <label className="cc-field cc-search">
            <span className="cc-label">Search</span>
            <input type="search" className="adm-input" placeholder="A title or an author" value={query} onChange={(e) => setQuery(e.target.value)} />
          </label>
          <div className="cc-field">
            <span className="cc-label" id="cc-src-label">Source</span>
            <div className="cc-chips" role="group" aria-labelledby="cc-src-label">
              {SOURCE_LIST.map((s) => (
                <button key={s.id} type="button" className="cc-chip" aria-pressed={source === s.id} onClick={() => pickSource(s.id)}>{s.name}</button>
              ))}
            </div>
          </div>
        </div>

        {startProblem && <p className="form-error" role="alert">{startProblem}</p>}
        {problem && (
          <div className="cc-problem" role="alert">
            <p className="form-error">{problem}</p>
            <button type="button" className="back-btn" onClick={() => setRetry((n) => n + 1)}>Try again</button>
          </div>
        )}
        {!search && !problem && <p className="cc-empty" role="status">Type a title or an author to search {sourceName(source)}.</p>}
        {search && !loading && !problem && data && results.length === 0 && <p className="cc-empty" role="status">{searchEmptyMessage(source, search)}</p>}

        <ul className="cc-results" aria-busy={loading} aria-label="Results">
          {loading && !data && Array.from({ length: 5 }, (_, i) => (
            <li key={i} className="cc-result is-skeleton" aria-hidden="true">
              <span className="cc-skel cc-result-cover" />
              <span className="cc-result-body"><span className="cc-skel cc-skel-text" /><span className="cc-skel cc-skel-text short" /></span>
            </li>
          ))}
          {results.map((r) => (
            <li key={`${r.source}-${r.id}`} className={`cc-result${loading ? " is-stale" : ""}`}>
              {r.coverUrl ? <img className="cc-result-cover" src={r.coverUrl} alt="" loading="lazy" referrerPolicy="no-referrer" /> : <span className="cc-result-cover is-none" aria-hidden="true" />}
              <div className="cc-result-body">
                <strong className="cc-result-title">{r.title}</strong>
                <span className="cc-result-meta">{resultMeta(r)}</span>
                {r.description && <p className="cc-result-desc">{r.description}</p>}
              </div>
              <button type="button" className="primary-btn cc-result-make" disabled={!!starting} aria-label={`Make a card from ${r.title}`} onClick={() => void make(r)}>
                {starting === r.id ? "Starting…" : "Make a card"}
              </button>
            </li>
          ))}
        </ul>

        {data && (page > 1 || data.hasMore) && (
          <nav className="pager" aria-label="Result pages">
            <button type="button" className="pager-btn" disabled={page === 1 || loading} onClick={() => (setPage(page - 1), window.scrollTo({ top: 0 }))}>‹ Prev</button>
            <span className="pager-info">Page {page}</span>
            <button type="button" className="pager-btn" disabled={!data.hasMore || loading} onClick={() => (setPage(page + 1), window.scrollTo({ top: 0 }))}>Next ›</button>
          </nav>
        )}
      </div>
    </div>
  );
}
