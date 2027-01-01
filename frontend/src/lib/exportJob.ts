import { api, getJson, sendJson } from "./api";
import { formatBytes } from "./format";

export type ExportMode = "tracks" | "files";
export type JobStatus = "queued" | "running" | "done" | "error" | "cancelled";

export interface ExportJob {
  jobId: string;
  status: JobStatus;
  /** 0 to 1. */
  progress: number;
  step: string;
  error?: string;
  fileName?: string;
  size?: number;
}

export const POLL_MS = 1000;

export const EXPORT_MODES: { mode: ExportMode; label: string; hint: string }[] = [
  { mode: "tracks", label: "Match Lantern tracks", hint: "One file per track as shown, chapters split, converted to .m4a." },
  { mode: "files", label: "Keep the original files", hint: "No splitting or converting." },
];

const jobUrl = (id: string) => `/api/admin/abs-export/jobs/${encodeURIComponent(id)}`;
export const downloadUrl = (id: string) => `${jobUrl(id)}/download`;

/** Whether the job will not change any more. */
export const isFinished = (status: JobStatus): boolean => status === "done" || status === "error" || status === "cancelled";

/** Progress bar value, 0 to 100, always a whole number inside the range. */
export function percent(progress: number): number {
  if (!Number.isFinite(progress)) return 0;
  return Math.round(Math.max(0, Math.min(1, progress)) * 100);
}

/** What to tell the person about a job, in one line. */
export function jobMessage(job: ExportJob): string {
  if (job.status === "queued") return "Waiting to start…";
  if (job.status === "cancelled") return "The export was canceled.";
  if (job.status === "error") return job.error || "The export failed. Try again.";
  if (job.status === "done") return "Your card file is ready.";
  return job.step || "Working…";
}

/** The file name with its size, as shown by the download button. */
export const fileLabel = (job: ExportJob): string =>
  [job.fileName, typeof job.size === "number" ? formatBytes(job.size) : ""].filter(Boolean).join(" · ");

export const startExport = (slug: string, mode: ExportMode) =>
  sendJson<{ jobId: string }>(`/api/admin/abs-cards/${encodeURIComponent(slug)}/export`, "POST", { mode });

export const fetchJob = (id: string) => getJson<ExportJob>(jobUrl(id));

export const cancelExport = (id: string) => sendJson(`${jobUrl(id)}/cancel`, "POST", {});

/**
 * Polls a job until it finishes or `signal` aborts, calling `onUpdate` with each answer.
 * A failed poll is retried a few times before the error is thrown.
 */
export async function pollJob(
  id: string,
  onUpdate: (job: ExportJob) => void,
  signal: AbortSignal,
  deps: { fetchJob?: (id: string) => Promise<ExportJob>; wait?: (ms: number) => Promise<void>; retries?: number } = {},
): Promise<ExportJob | null> {
  const get = deps.fetchJob ?? fetchJob;
  const wait = deps.wait ?? ((ms) => new Promise<void>((r) => setTimeout(r, ms)));
  let failures = 0;
  while (!signal.aborted) {
    try {
      const job = await get(id);
      failures = 0;
      if (signal.aborted) return null;
      onUpdate(job);
      if (isFinished(job.status)) return job;
    } catch (err) {
      if (++failures > (deps.retries ?? 3)) throw err;
    }
    await wait(POLL_MS);
  }
  return null;
}

/** What a reopened dialog does with the card's latest job: keep watching it, show its result, or start fresh. */
export function resumeState(job: ExportJob | null): "watch" | "show" | "fresh" {
  if (!job) return "fresh";
  if (!isFinished(job.status)) return "watch";
  return job.status === "done" ? "show" : "fresh";
}

/** The card's newest export (running, or done and not yet expired), or null when there is none. */
export async function fetchLatest(slug: string): Promise<ExportJob | null> {
  const res = await api(`/api/admin/abs-cards/${encodeURIComponent(slug)}/export`);
  if (res.status === 404) return null;
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(typeof data.detail === "string" ? data.detail : "Something went wrong. Try again.");
  return data as ExportJob;
}

/** A refused start because this card is already being exported (HTTP 409 from the server). */
export const isAlreadyRunning = (err: Error): boolean => /already being exported/i.test(err.message);
