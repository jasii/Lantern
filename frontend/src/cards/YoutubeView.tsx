import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, jsonBody } from "../lib/api";
import type { DraftPrefill } from "../lib/cardJobs";
import { importProblem } from "../lib/sources";
import { NOT_RUNNING, YOUTUBE_IMPORT_URL, YOUTUBE_LIST_URL, youtubeProblem, type VideoListing, type YoutubeStatus } from "../lib/youtube";
import { PageHead } from "./bits";
import { ImportJob } from "./ImportJob";
import { VideoList } from "./VideoList";

interface Props {
  active: boolean;
  /** How the helper stands, or null until known. */
  status: YoutubeStatus | null;
  /** The audio is downloaded: open it on the Create page. */
  onReview: (draftId: string, prefill: DraftPrefill) => void;
}

const detailOf = (data: { detail?: unknown }) => (typeof data?.detail === "string" ? data.detail : "");

/** YouTube: paste a link, tick videos, and make a card of their audio. */
export function YoutubeView({ active, status, onReview }: Props) {
  const [text, setText] = useState("");
  const [open, setOpen] = useState<{ url: string; listing: VideoListing } | null>(null);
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

  const find = async (e: FormEvent) => {
    e.preventDefault();
    const url = text.trim();
    if (!url) return;
    const mine = ++asked.current;
    setLoading(true);
    setProblem("");
    try {
      const res = await api(YOUTUBE_LIST_URL, jsonBody("POST", { url }));
      const data = await res.json().catch(() => ({}));
      if (mine !== asked.current) return;
      if (res.ok) {
        setOpen({ url, listing: data as VideoListing });
        setStartProblem("");
        window.scrollTo({ top: 0 });
      } else setProblem(youtubeProblem(res.status, detailOf(data)));
    } catch {
      if (mine === asked.current) setProblem(youtubeProblem(0));
    }
    if (mine === asked.current) setLoading(false);
  };

  const get = async (videos: string[]) => {
    if (!open) return;
    setStarting(true);
    setStartProblem("");
    try {
      const res = await api(YOUTUBE_IMPORT_URL, jsonBody("POST", { url: open.url, videos }));
      const data = await res.json().catch(() => ({}));
      if (res.ok) setJobId((data as { jobId: string }).jobId);
      else setStartProblem(importProblem(res.status, detailOf(data)));
    } catch {
      setStartProblem(importProblem(0));
    }
    setStarting(false);
  };

  if (jobId && open) {
    return (
      <div className="cc-sources">
        <PageHead title="YouTube" />
        <ImportJob key={jobId} jobId={jobId} title={open.listing.title} active={active} hint="This can take a while. You can leave this page." onReview={onReview} onRetried={setJobId} onDone={() => setJobId(null)} />
      </div>
    );
  }

  if (open) {
    return (
      <div className="cc-sources">
        <PageHead back={{ label: "YouTube", onClick: () => (setOpen(null), setLoading(false)) }} title={open.listing.videos.length > 1 ? "Pick videos" : "Get audio"} />
        <VideoList key={open.url} listing={open.listing} starting={starting} problem={startProblem} onGet={(ids) => void get(ids)} />
      </div>
    );
  }

  const down = status && !status.available ? NOT_RUNNING : "";
  return (
    <div className="cc-sources">
      <PageHead title="YouTube">
        Paste a link and turn its audio into a card.
      </PageHead>
      <div className="panel cc-work-panel">
        <form className="cc-toolbar cc-src-bar" role="search" onSubmit={(e) => void find(e)}>
          <label className="cc-field cc-search">
            <span className="cc-label">YouTube link</span>
            <input type="search" inputMode="url" className="adm-input" value={text} onChange={(e) => setText(e.target.value)} />
          </label>
          <button type="submit" className="primary-btn cc-search-go" disabled={loading || !text.trim()}>Find</button>
        </form>

        {(problem || down) && <p className="form-error" role="alert">{problem || down}</p>}
        {loading && <p className="cc-loading" role="status">Looking…</p>}
      </div>
    </div>
  );
}
