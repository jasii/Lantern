import { useCallback, useEffect, useRef, useState } from "react";
import { getJson, sendJson } from "../lib/api";
import { failedFiles, failedHeading, isRunning, jobFailed, jobKindLabel, jobProblem, jobStatusText, jobTitle, JOBS_URL, mayNeedAttention, percentDone, retryLabel, retryUrl, sourceDraft, stripJobs, type CardJob, type DraftPrefill } from "../lib/cardJobs";
import { ProgressBar } from "./bits";

const DISMISSED_KEY = "lantern_cards_dismissed_jobs";
const DISMISSED_KEPT = 200;

/** Jobs whose notice was hidden, remembered on this device so a hidden failure stays hidden. */
function readDismissed(): Set<string> {
  try {
    const list: unknown = JSON.parse(localStorage.getItem(DISMISSED_KEY) || "[]");
    return new Set(Array.isArray(list) ? list.filter((x): x is string => typeof x === "string") : []);
  } catch {
    return new Set();
  }
}

function saveDismissed(ids: ReadonlySet<string>) {
  try {
    localStorage.setItem(DISMISSED_KEY, JSON.stringify([...ids].slice(-DISMISSED_KEPT)));
  } catch {
    // Storage is full or off: the notice stays hidden until the page is reloaded.
  }
}

/** The jobs, kept fresh while `active`: quickly while one runs, now and then otherwise. */
function useJobs(active: boolean) {
  const [jobs, setJobs] = useState<CardJob[] | null>(null);
  const [problem, setProblem] = useState("");
  // A finished job's results (its card, its error) come from its own route; asked for once, or until its draft is gone.
  const details = useRef(new Map<string, CardJob>());
  const [, bump] = useState(0);
  const latest = useRef<CardJob[]>([]);

  const load = useCallback(async () => {
    try {
      const { jobs: list } = await getJson<{ jobs: CardJob[] }>(JOBS_URL);
      latest.current = list;
      setJobs(list);
      setProblem("");
      const wanted = list.filter((j) => {
        const known = details.current.get(j.id);
        return mayNeedAttention(j) && (!known || !!sourceDraft(known));
      });
      await Promise.all(
        wanted.map((j) =>
          getJson<CardJob>(`${JOBS_URL}/${j.id}`).then(
            (full) => void details.current.set(j.id, full),
            () => undefined, // the list line is still shown without its results
          ),
        ),
      );
      if (wanted.length) bump((n) => n + 1);
    } catch (err) {
      setProblem((err as Error).message);
    }
  }, []);

  const running = (jobs ?? []).some(isRunning);
  useEffect(() => {
    if (!active) return;
    void load();
    const timer = setInterval(() => void load(), running ? 1500 : 8000);
    return () => clearInterval(timer);
  }, [active, running, load]);

  const merged = (jobs ?? []).map((j) => (isRunning(j) ? j : { ...j, ...details.current.get(j.id), counts: j.counts }));
  return { jobs: jobs ? merged : null, problem, reload: load };
}

/** What is being made now and what needs a look, above the tiles. Nothing at all when there is nothing to say. */
export function JobsStrip({ active, onSeeImport, onReviewDraft, onSettled, onDrafts }: { active: boolean; onSeeImport: () => void; onReviewDraft: (draftId: string, prefill: DraftPrefill) => void; /** A job just ended, so the lists beside this may have changed. */ onSettled?: () => void; /** The unfinished cards offered here, so no other list repeats them. */ onDrafts?: (draftIds: string) => void }) {
  const { jobs, problem, reload } = useJobs(active);
  const runningCount = (jobs ?? []).filter(isRunning).length;
  const before = useRef(0);
  useEffect(() => {
    if (runningCount < before.current) onSettled?.();
    before.current = runningCount;
  }, [runningCount, onSettled]);
  const [dismissed, setDismissed] = useState<ReadonlySet<string>>(readDismissed);
  const shown = stripJobs(jobs ?? [], dismissed);
  const drafts = shown.map((j) => sourceDraft(j)?.draftId ?? "").filter(Boolean).join(" ");
  useEffect(() => onDrafts?.(drafts), [drafts, onDrafts]);
  if (!shown.length && !problem) return null;

  const dismiss = (id: string) =>
    setDismissed((d) => {
      const next = new Set(d).add(id);
      saveDismissed(next);
      return next;
    });

  return (
    <section className="cc-jobs" aria-labelledby="cc-jobs-title">
      <h2 id="cc-jobs-title" className="cc-jobs-title">In progress</h2>
      {problem && <p className="form-error" role="alert">{problem}</p>}
      <ul className="cc-job-list">
        {shown.map((job) => (
          <JobRow key={job.id} job={job} onChanged={reload} onSeeImport={onSeeImport} onReviewDraft={onReviewDraft} onDismiss={() => dismiss(job.id)} />
        ))}
      </ul>
    </section>
  );
}

function JobRow({ job, onChanged, onSeeImport, onReviewDraft, onDismiss }: { job: CardJob; onChanged: () => Promise<void>; onSeeImport: () => void; onReviewDraft: (draftId: string, prefill: DraftPrefill) => void; onDismiss: () => void }) {
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState("");
  const running = isRunning(job);
  const failed = jobFailed(job);
  const draft = sourceDraft(job);
  const again = retryLabel(job);
  useEffect(() => {
    // A cancel asked for here has landed.
    setBusy(false);
  }, [job.status]);

  const cancel = async () => {
    setBusy(true);
    setProblem("");
    try {
      await sendJson(`${JOBS_URL}/${job.id}/cancel`, "POST", {});
      await onChanged();
    } catch (err) {
      setProblem((err as Error).message);
      setBusy(false);
    }
  };

  // The new job takes this one's place in the list.
  const retry = async () => {
    setBusy(true);
    setProblem("");
    try {
      await sendJson(retryUrl(job.id), "POST", {});
      onDismiss();
      await onChanged();
    } catch (err) {
      setProblem((err as Error).message);
    }
    setBusy(false);
  };

  return (
    <li className={`cc-job${failed ? " is-failed" : ""}`}>
      <div className="cc-job-main">
        <strong className="cc-job-title">{jobTitle(job)}</strong>
        <span className="cc-kind">{jobKindLabel(job)}</span>
      </div>
      {running && <ProgressBar percent={percentDone(job)} label={jobTitle(job)} valueText={jobStatusText(job)} />}
      <p className={`cc-job-text${failed ? " is-error" : ""}`} role={running ? undefined : "status"}>
        {jobStatusText(job)}
        {!running && failed && job.kind === "import" && jobProblem(job) ? ` ${jobProblem(job)}` : ""}
      </p>
      {running && job.note && <p className="cc-job-text">{job.note}</p>}
      {failedFiles(job).length > 0 && <p className="cc-job-text is-error">{failedHeading(job)}: {failedFiles(job).map((f) => f.title).join(", ")}</p>}
      {problem && <p className="form-error" role="alert">{problem}</p>}
      <div className="cc-job-actions">
        {running && <button type="button" className="back-btn" disabled={busy} onClick={() => void cancel()}>{busy ? "Stopping…" : "Cancel"}</button>}
        {running && job.kind === "import" && <button type="button" className="back-btn" onClick={onSeeImport}>See progress</button>}
        {draft && <button type="button" className="primary-btn" onClick={() => onReviewDraft(draft.draftId, draft.prefill)}>Review and make</button>}
        {again && <button type="button" className="back-btn" disabled={busy} onClick={() => void retry()}>{again}</button>}
        {!running && <button type="button" className="adm-link" aria-label={`Dismiss ${jobTitle(job)}`} onClick={onDismiss}>Dismiss</button>}
      </div>
    </li>
  );
}
