import { sendJson, getJson } from "./api";
import { isFinished, jobMessage, pollJob, type ExportJob } from "./exportJob";

/** A card with edits can be downloaded as a fresh copy with them in, or as the file that was added. */
export type ArchiveChoice = "edited" | "original";

export const ARCHIVE_CHOICES: { choice: ArchiveChoice; label: string; hint: string }[] = [
  { choice: "edited", label: "With my edits", hint: "A fresh copy with your titles, pictures and details. Audio files are numbered 01, 02, so they stay in order." },
  { choice: "original", label: "Original", hint: "The card file exactly as it was added." },
];

const jobUrl = (id: string) => `/api/edited-archives/${encodeURIComponent(id)}`;
export const editedDownloadUrl = (id: string) => `${jobUrl(id)}/download`;

export const startCopy = (slug: string) => sendJson<{ jobId: string }>(`/api/cards/${encodeURIComponent(slug)}/edited-archive`, "POST", {});
export const fetchCopy = (id: string) => getJson<ExportJob>(jobUrl(id));
export const cancelCopy = (id: string) => sendJson(`${jobUrl(id)}/cancel`, "POST", {});

/** What to tell the person about their copy, in one line. */
export function copyMessage(job: ExportJob): string {
  if (job.status === "running") return "Making your copy…";
  if (job.status === "done") return "Your copy is ready.";
  if (job.status === "cancelled") return "The copy was canceled.";
  if (job.status === "error") return job.error || "Your copy could not be made. Try again.";
  return jobMessage(job);
}

export interface CopyDeps {
  start: (slug: string) => Promise<{ jobId: string }>;
  fetchJob: (id: string) => Promise<ExportJob>;
  cancel: (id: string) => Promise<unknown>;
  wait?: (ms: number) => Promise<void>;
}

/**
 * One try at making a copy. `stop` ends the polling and cancels the job, even one whose start has not been
 * answered yet. After `keep` (the download has started) the job and its file are left alone.
 */
export function copyRun(
  slug: string,
  on: { job: (job: ExportJob) => void; error: (message: string) => void },
  deps: CopyDeps = { start: startCopy, fetchJob: fetchCopy, cancel: cancelCopy },
) {
  const ctl = new AbortController();
  let id = "";
  let kept = false;
  let over = false;
  // Only tidying up: the server removes old copies by itself.
  const cancel = () => void deps.cancel(id).catch(() => {});

  const done = (async () => {
    try {
      id = (await deps.start(slug)).jobId;
      if (ctl.signal.aborted) return cancel();
      on.job({ jobId: id, status: "queued", progress: 0, step: "" });
      await pollJob(
        id,
        (job) => {
          over = isFinished(job.status) && job.status !== "done";
          on.job(job);
        },
        ctl.signal,
        { fetchJob: deps.fetchJob, wait: deps.wait },
      );
    } catch (err) {
      if (!ctl.signal.aborted) on.error((err as Error).message);
    }
  })();

  return {
    done,
    keep: () => {
      kept = true;
    },
    stop: () => {
      if (ctl.signal.aborted) return;
      ctl.abort();
      if (id && !kept && !over) cancel();
    },
  };
}
