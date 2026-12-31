import { useEffect, useRef, useState } from "react";
import {
  cancelExport,
  downloadUrl,
  EXPORT_MODES,
  fetchLatest,
  fileLabel,
  isAlreadyRunning,
  isFinished,
  jobMessage,
  pollJob,
  resumeState,
  startExport,
  type ExportJob,
  type ExportMode,
} from "../lib/exportJob";
import { JobProgress } from "./JobProgress";

/** Server admin dialog: pick how to export an Audiobookshelf card, watch it work, then download the file. */
export function ExportDialog({ slug, onClose }: { slug: string; onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [mode, setMode] = useState<ExportMode>("tracks");
  const [job, setJob] = useState<ExportJob | null>(null);
  const [starting, setStarting] = useState(false);
  const [error, setError] = useState("");
  const polling = useRef<AbortController | null>(null);

  useEffect(() => {
    dialog.current?.showModal();
    return () => polling.current?.abort();
  }, []);

  // Closing the dialog leaves a running export going: pick it (or its finished file) up again.
  const resume = async (): Promise<boolean> => {
    const latest = await fetchLatest(slug);
    const action = resumeState(latest);
    if (!latest || action === "fresh") return false;
    setJob(latest);
    if (action === "watch") watch(latest.jobId);
    return true;
  };
  useEffect(() => {
    let alive = true;
    // Only a convenience: the dialog works without it.
    fetchLatest(slug).then(
      (latest) => {
        if (!alive || !latest || resumeState(latest) === "fresh") return;
        setJob((now) => now ?? latest);
        if (resumeState(latest) === "watch") watch(latest.jobId);
      },
      () => {},
    );
    return () => {
      alive = false;
    };
  }, [slug]);

  const watch = (id: string) => {
    polling.current?.abort();
    const ctl = new AbortController();
    polling.current = ctl;
    pollJob(id, setJob, ctl.signal).catch((err: Error) => setError(err.message));
  };

  const start = async () => {
    setStarting(true);
    setError("");
    try {
      const { jobId } = await startExport(slug, mode);
      setJob({ jobId, status: "queued", progress: 0, step: "" });
      watch(jobId);
    } catch (err) {
      // Already running (closed and reopened, or started elsewhere): carry on with that one.
      const resumed = isAlreadyRunning(err as Error) && (await resume().catch(() => false));
      if (!resumed) setError((err as Error).message);
    } finally {
      setStarting(false);
    }
  };

  const cancel = async () => {
    if (!job) return;
    setError("");
    try {
      await cancelExport(job.jobId);
    } catch (err) {
      setError((err as Error).message);
    }
  };

  const active = job && !isFinished(job.status);
  const again = () => (setJob(null), setError(""));

  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog export-dialog"
      aria-labelledby="export-title"
      onClose={onClose}
      onClick={(e) => e.target === dialog.current && dialog.current?.close()}
    >
      <h2 id="export-title">Download .7z</h2>
      {!job && (
        <fieldset className="export-modes" disabled={starting}>
          <legend className="sr-only">How to export</legend>
          {EXPORT_MODES.map((m) => (
            <label key={m.mode} className="export-mode">
              <input type="radio" name="export-mode" value={m.mode} checked={mode === m.mode} onChange={() => setMode(m.mode)} />
              <span>
                <strong>{m.label}</strong>
                <span className="adm-sub">{m.hint}</span>
              </span>
            </label>
          ))}
        </fieldset>
      )}
      {job && <JobProgress job={job} label="Export progress" message={jobMessage(job)} />}
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="info-actions">
        {!job && <button type="button" className="card-open-btn" disabled={starting} onClick={() => void start()}>{starting ? "Starting…" : "Start"}</button>}
        {active && <button type="button" className="back-btn" onClick={() => void cancel()}>Cancel</button>}
        {job?.status === "done" && (
          <a className="card-open-btn export-download" href={downloadUrl(job.jobId)} download={job.fileName}>
            Download <span>{fileLabel(job)}</span>
          </a>
        )}
        {job?.status === "done" && <button type="button" className="back-btn" onClick={again}>Export a different version</button>}
        {job && isFinished(job.status) && job.status !== "done" && <button type="button" className="back-btn" onClick={again}>Try again</button>}
        <button type="button" className="back-btn" onClick={() => dialog.current?.close()}>{active ? "Hide" : "Close"}</button>
      </div>
    </dialog>
  );
}
