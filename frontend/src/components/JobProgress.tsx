import { percent, type ExportJob } from "../lib/exportJob";

/** A job's progress bar with a line of status text under it. */
export function JobProgress({ job, label, message }: { job: ExportJob; label: string; message: string }) {
  const value = job.status === "done" ? 100 : percent(job.progress);
  return (
    <div className="export-progress">
      <div
        className="export-bar"
        role="progressbar"
        aria-label={label}
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={value}
        aria-valuetext={`${value}%`}
      >
        <span className="export-bar-fill" style={{ width: `${value}%` }} />
      </div>
      <p className="summary-hint" role="status">{message}</p>
    </div>
  );
}
