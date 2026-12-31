import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, jsonBody } from "../lib/api";
import type { DraftPrefill } from "../lib/cardJobs";
import { importProblem } from "../lib/sources";
import { episodeCountText, isFeedAddress, PODCAST_FEED_URL, PODCAST_IMPORT_URL, podcastEmptyMessage, podcastProblem, podcastSearchUrl, type PodcastFeed, type PodcastResult } from "../lib/podcasts";
import { PageHead } from "./bits";
import { EpisodeList } from "./EpisodeList";
import { ImportJob } from "./ImportJob";

interface Props {
  active: boolean;
  /** The audio is downloaded: open it on the Create page. */
  onReview: (draftId: string, prefill: DraftPrefill) => void;
}

/** A request's answer, or the plain words for why there is none. */
async function ask<T>(url: string, opts?: RequestInit): Promise<T> {
  let res: Response;
  try {
    res = await api(url, opts);
  } catch {
    throw new Error(podcastProblem(0));
  }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(podcastProblem(res.status, typeof data?.detail === "string" ? data.detail : ""));
  return data as T;
}

/** Podcasts: search for one (or give its feed address), tick episodes, and make a card of them. */
export function PodcastsView({ active, onReview }: Props) {
  const [text, setText] = useState("");
  const [found, setFound] = useState<{ query: string; results: PodcastResult[] } | null>(null);
  const [open, setOpen] = useState<{ url: string; feed: PodcastFeed } | null>(null);
  const [loading, setLoading] = useState(false);
  const [problem, setProblem] = useState("");
  const [jobId, setJobId] = useState<string | null>(null);
  const [starting, setStarting] = useState(false);
  const [startProblem, setStartProblem] = useState("");
  // Only the newest request's answer counts.
  const asked = useRef(0);

  // Leaving the page stops watching; the Cards start screen lists the job and offers the review.
  useEffect(() => {
    if (!active) setJobId(null);
  }, [active]);

  const request = async <T,>(url: string, opts: RequestInit | undefined, take: (reply: T) => void) => {
    const mine = ++asked.current;
    setLoading(true);
    setProblem("");
    try {
      const reply = await ask<T>(url, opts);
      if (mine === asked.current) take(reply);
    } catch (err) {
      if (mine === asked.current) setProblem((err as Error).message);
    }
    if (mine === asked.current) setLoading(false);
  };

  const openFeed = (url: string) =>
    void request<PodcastFeed>(PODCAST_FEED_URL, jsonBody("POST", { url }), (feed) => {
      setOpen({ url, feed });
      setStartProblem("");
      window.scrollTo({ top: 0 });
    });

  const search = (e: FormEvent) => {
    e.preventDefault();
    const query = text.trim();
    if (!query) return;
    if (isFeedAddress(query)) return openFeed(query);
    setFound(null);
    void request<{ results: PodcastResult[] }>(podcastSearchUrl(query), undefined, (reply) => setFound({ query, results: reply.results }));
  };

  const get = async (episodes: string[]) => {
    if (!open) return;
    setStarting(true);
    setStartProblem("");
    try {
      const res = await api(PODCAST_IMPORT_URL, jsonBody("POST", { url: open.url, episodes }));
      const data = await res.json().catch(() => ({}));
      if (res.ok) setJobId((data as { jobId: string }).jobId);
      else setStartProblem(importProblem(res.status, typeof data?.detail === "string" ? data.detail : ""));
    } catch {
      setStartProblem(importProblem(0));
    }
    setStarting(false);
  };

  if (jobId && open) {
    return (
      <div className="cc-sources">
        <PageHead title="Podcasts" />
        <ImportJob key={jobId} jobId={jobId} title={open.feed.title} active={active} onReview={onReview} onRetried={setJobId} onDone={() => setJobId(null)} />
      </div>
    );
  }

  if (open) {
    return (
      <div className="cc-sources">
        <PageHead back={{ label: "Podcasts", onClick: () => setOpen(null) }} title="Podcasts" />
        <EpisodeList key={open.url} feed={open.feed} starting={starting} problem={startProblem} onGet={(ids) => void get(ids)} />
      </div>
    );
  }

  return (
    <div className="cc-sources">
      <PageHead title="Podcasts">
        Pick episodes and turn them into a card.
      </PageHead>
      <div className="panel cc-work-panel">
        <form className="cc-toolbar cc-src-bar" role="search" onSubmit={search}>
          <label className="cc-field cc-search">
            <span className="cc-label">Podcast name or feed address</span>
            <input type="search" className="adm-input" value={text} onChange={(e) => setText(e.target.value)} />
          </label>
          <button type="submit" className="primary-btn cc-search-go" disabled={loading || !text.trim()}>Search</button>
        </form>

        {problem && <p className="form-error" role="alert">{problem}</p>}
        {loading && <p className="cc-loading" role="status">Looking…</p>}
        {!loading && !problem && found && found.results.length === 0 && <p className="cc-empty" role="status">{podcastEmptyMessage(found.query)}</p>}
        <PodcastResults results={found?.results ?? []} disabled={loading} onOpen={openFeed} />
      </div>
    </div>
  );
}

export function PodcastResults({ results, disabled, onOpen }: { results: PodcastResult[]; disabled: boolean; onOpen: (feedUrl: string) => void }) {
  return (
    <ul className="cc-results" aria-label="Results">
      {results.map((r) => (
        <li key={r.id} className="cc-result">
          {r.coverUrl ? <img className="cc-result-cover" src={r.coverUrl} alt="" loading="lazy" referrerPolicy="no-referrer" /> : <span className="cc-result-cover is-none" aria-hidden="true" />}
          <div className="cc-result-body">
            <strong className="cc-result-title">{r.title}</strong>
            <span className="cc-result-meta">{[r.author, r.episodeCount ? episodeCountText(r.episodeCount) : ""].filter(Boolean).join(" · ")}</span>
          </div>
          <button type="button" className="primary-btn cc-result-make" disabled={disabled} aria-label={`Episodes of ${r.title}`} onClick={() => onOpen(r.feedUrl)}>
            Episodes
          </button>
        </li>
      ))}
    </ul>
  );
}
