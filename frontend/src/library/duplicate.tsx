import { createContext, useContext, useEffect, useRef, useState } from "react";
import { ProgressBar } from "../cards/bits";
import { useJob } from "../cards/useJob";
import { sendJson } from "../lib/api";
import { isRunning, JOBS_URL, percentDone, type CardJob, type DraftPrefill } from "../lib/cardJobs";

export const DUPLICATE_URL = "/api/admin/cards/duplicate";

/** Opens the card maker with a draft. Null for whoever may not add cards, who gets no Duplicate button. */
export const DuplicateContext = createContext<((draftId: string, prefill: DraftPrefill) => void) | null>(null);

/** How far the copy is, while it runs. */
export const copyingText = (job: Pick<CardJob, "done" | "total"> | null) => (job && job.total > 1 ? `Copying audio, ${job.done} of ${job.total - 1}…` : "Getting ready…");

/** Copies a card into a new draft, with the progress in place of the button. Closing what holds it leaves the job
 * running, and the Cards page lists it. */
export function DuplicateCard({ slug, label = "Duplicate card", onLeave }: { slug: string; label?: string; /** Closes what holds this, before the card maker opens. */ onLeave: () => void }) {
  const openDraft = useContext(DuplicateContext);
  const [jobId, setJobId] = useState<string | null>(null);
  const [starting, setStarting] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [problem, setProblem] = useState("");
  const { job, problem: asking } = useJob(jobId);
  const after = useRef({ openDraft, onLeave });
  after.current = { openDraft, onLeave };

  useEffect(() => {
    // The last job's answer is still here for a moment after a new one starts.
    if (!jobId || !job || job.id !== jobId || isRunning(job)) return;
    const line = job.results?.[0];
    setJobId(null);
    setStopping(false);
    if (line?.status === "created" && line.draftId) {
      after.current.onLeave();
      after.current.openDraft?.(line.draftId, line.prefill ?? {});
    } else if (job.status !== "cancelled") setProblem(line?.message ? `Not copied: ${line.message}` : "Not copied. Try again.");
  }, [job, jobId]);

  if (!openDraft) return null;

  const start = async () => {
    setStarting(true);
    setProblem("");
    try {
      setJobId((await sendJson<{ jobId: string }>(DUPLICATE_URL, "POST", { slug })).jobId);
    } catch (err) {
      setProblem((err as Error).message);
    }
    setStarting(false);
  };

  const cancel = async () => {
    setStopping(true);
    setProblem("");
    try {
      await sendJson(`${JOBS_URL}/${jobId}/cancel`, "POST", {});
    } catch (err) {
      setProblem((err as Error).message);
      setStopping(false);
    }
  };

  if (jobId) {
    const said = copyingText(job);
    return (
      <div className="info-duplicate">
        <ProgressBar percent={job ? percentDone(job) : 0} label="Copying the card" valueText={said} />
        <p className="cc-hint" role="status">{said}</p>
        <button type="button" className="back-btn" disabled={stopping} onClick={() => void cancel()}>{stopping ? "Stopping…" : "Cancel"}</button>
        {(problem || asking) && <p className="form-error" role="alert">{problem || asking}</p>}
      </div>
    );
  }
  return (
    <>
      <button type="button" className="back-btn" disabled={starting} onClick={() => void start()}>{starting ? "Starting…" : label}</button>
      {problem && <p className="form-error info-duplicate" role="alert">{problem}</p>}
    </>
  );
}
