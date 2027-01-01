import { useEffect, useRef, useState } from "react";
import { api, jsonBody, sendJson } from "../lib/api";
import { failedFiles, failedHeading, isRunning, jobProblem, jobStatusText, JOBS_URL, percentDone, retryLabel, retryUrl, sourceDraft, type CardJob, type DraftPrefill } from "../lib/cardJobs";
import { ProgressBar } from "./bits";
import { useJob } from "./useJob";

interface Props {
  jobId: string;
  title: string;
  active: boolean;
  /** The audio is downloaded: open it on the Create page. */
  onReview: (draftId: string, prefill: DraftPrefill) => void;
  /** A new job took over, for the files that failed. */
  onRetried: (jobId: string) => void;
  onDone: () => void;
  /** Said under the progress. */
  hint?: string;
}

/** The import job of a free source, a podcast or YouTube: progress and Cancel; when the audio is in, the Create page opens on it. */
export function ImportJob({ jobId, title, active, onReview, onRetried, onDone, hint = "You can leave this page. Find the audio under Cards when it is ready." }: Props) {
  const { job, problem, set } = useJob(jobId);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState("");
  const opened = useRef(false);
  const running = job === null || isRunning(job);
  const draft = job ? sourceDraft(job) : null;
  // With files missing, the person reads which before going on.
  const complete = !!job && !!draft && !failedFiles(job).length;

  const review = () => {
    if (!draft) return;
    onReview(draft.draftId, draft.prefill);
    onDone();
  };

  useEffect(() => {
    if (!complete || !active || opened.current) return;
    opened.current = true;
    review();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [complete, active]);

  const cancel = async () => {
    setBusy(true);
    setNote("");
    try {
      const res = await api(`${JOBS_URL}/${jobId}/cancel`, jsonBody("POST", {}));
      if (!res.ok) throw new Error("Could not stop it. Try again.");
      set((await res.json()) as CardJob);
    } catch (err) {
      setNote((err as Error).message);
    }
    setBusy(false);
  };

  const retry = async () => {
    setBusy(true);
    setNote("");
    try {
      onRetried((await sendJson<{ jobId: string }>(retryUrl(jobId), "POST", {})).jobId);
    } catch (err) {
      setNote((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <section className="cc-making panel" aria-live="polite">
      {(problem || note) && <p className="form-error" role="alert">{problem || note}</p>}
      <p className="cc-making-title">{title}</p>
      {running && (
        <>
          <ProgressBar percent={job ? percentDone(job) : 0} label="Getting the audio" valueText={job ? jobStatusText(job) : "Getting ready"} />
          <p role="status">{job ? jobStatusText(job) : "Getting ready"}</p>
          {job?.note && <p className="cc-hint" role="status">{job.note}</p>}
          <p className="cc-hint">{hint}</p>
          <div className="cc-making-actions">
            <button type="button" className="back-btn" disabled={busy} onClick={() => void cancel()}>{busy ? "Stopping…" : "Cancel"}</button>
          </div>
        </>
      )}
      {job && !running && !complete && <ImportResult job={job} busy={busy} onRetry={() => void retry()} onReview={review} onDone={onDone} />}
    </section>
  );
}

/** How an import ended when it did not simply work: what failed, and what can be done. */
export function ImportResult({ job, busy, onRetry, onReview, onDone }: { job: CardJob; busy: boolean; onRetry: () => void; onReview: () => void; onDone: () => void }) {
  const failed = failedFiles(job);
  const draft = sourceDraft(job);
  const again = retryLabel(job);
  return (
    <>
      <p className="form-error" role="status">{(draft ? failedHeading(job) : jobProblem(job)) || jobStatusText(job)}</p>
      {failed.length > 0 && (
        <ul className="cc-box" aria-label={failedHeading(job)}>
          {failed.map((f, i) => (
            <li key={i} className="cc-row cc-row-plain">
              <span className="cc-row-text">
                <span className="cc-row-title">{f.title}</span>
                <span className="cc-hint">{f.message}</span>
              </span>
            </li>
          ))}
        </ul>
      )}
      <div className="cc-making-actions">
        {draft && <button type="button" className="primary-btn" onClick={onReview}>Review and make</button>}
        {again && <button type="button" className={draft ? "back-btn" : "primary-btn"} disabled={busy} onClick={onRetry}>{again}</button>}
        {!draft && <button type="button" className={again ? "back-btn" : "primary-btn"} onClick={onDone}>Back to the results</button>}
      </div>
    </>
  );
}
