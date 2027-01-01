import { useEffect, useRef, useState } from "react";
import { sendJson } from "../lib/api";
import { isRunning, openableSlug, percentDone, jobStatusText, JOBS_URL, jobProblem, sentForApproval, type CardJob } from "../lib/cardJobs";
import { PageHead, ProgressBar } from "./bits";
import { useJob } from "./useJob";

/** The make job: progress and Cancel, then Card ready (or what went wrong). */
export function Making({ jobId, title, onBack, onLeave, onAnother, openCard, onMade }: { jobId: string; title: string; onBack: () => void; onLeave: () => void; onAnother: () => void; openCard: (slug: string) => Promise<void>; onMade: () => void }) {
  const { job, problem, set } = useJob(jobId);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState("");
  const running = job === null || isRunning(job);
  const slug = job ? openableSlug(job) : "";
  const made = !!slug;
  const sent = !!job && !running && sentForApproval(job);
  const sentTitle = useRef<HTMLParagraphElement>(null);
  useEffect(() => {
    if (sent) sentTitle.current?.focus({ preventScroll: true });
  }, [sent]);

  const madeRef = useRef(onMade);
  madeRef.current = onMade;
  useEffect(() => {
    if (made) madeRef.current();
  }, [made]);

  const cancel = async () => {
    setBusy(true);
    setNote("");
    try {
      set(await sendJson<CardJob>(`${JOBS_URL}/${jobId}/cancel`, "POST", {}));
    } catch (err) {
      setNote((err as Error).message);
    }
    setBusy(false);
  };

  return (
    <div className="cc-create">
      <PageHead title={made ? "Card ready" : sent ? "Sent for approval" : running ? "Making your card" : "Your card"} />
      <section className="cc-making panel" aria-live="polite">
        {(problem || note) && <p className="form-error" role="alert">{problem || note}</p>}
        {running && (
          <>
            <p className="cc-making-title">{title || "Your card"}</p>
            <ProgressBar percent={job ? percentDone(job) : 0} label="Making the card" valueText={job ? jobStatusText(job) : "Getting ready"} />
            <p role="status">{job ? jobStatusText(job) : "Getting ready"}</p>
            <p className="cc-hint">You can leave this page. The card keeps being made and shows under Cards.</p>
            <div className="cc-making-actions">
              <button type="button" className="back-btn" disabled={busy} onClick={() => void cancel()}>{busy ? "Stopping…" : "Cancel"}</button>
            </div>
          </>
        )}
        {job && !running && made && (
          <>
            <p className="cc-making-title">{job.results?.[0]?.title || title}</p>
            <p role="status">The card is in your library and shared like any new card.</p>
            <div className="cc-making-actions">
              <button type="button" className="primary-btn" onClick={() => openCard(slug).catch((err: Error) => setNote(err.message))}>Open card</button>
              <button type="button" className="back-btn" onClick={onAnother}>Make another</button>
            </div>
          </>
        )}
        {sent && (
          <>
            <p className="cc-making-title" ref={sentTitle} tabIndex={-1}>{job.results?.[0]?.title || title}</p>
            <p role="status">Sent for approval. It shows in the library once the Lantern admin approves it.</p>
            <div className="cc-making-actions">
              <button type="button" className="primary-btn" onClick={onAnother}>Make another</button>
              <button type="button" className="back-btn" onClick={() => (onAnother(), onLeave())}>See cards you sent</button>
            </div>
          </>
        )}
        {job && !running && !made && !sent && (
          <>
            <p className="cc-making-title">{job.status === "done" ? "The card could not be made" : "Stopped"}</p>
            <p className={job.status === "done" ? "form-error" : undefined} role="status">
              {jobProblem(job) || jobStatusText(job)}
            </p>
            <p className="cc-hint">Your audio and details are still here.</p>
            <div className="cc-making-actions">
              <button type="button" className="primary-btn" onClick={onBack}>Back to the card</button>
            </div>
          </>
        )}
      </section>
    </div>
  );
}
