/** Background jobs on the Cards page. */

export type JobKind = "import" | "create" | "source" | "original" | "duplicate";
export type JobStatus = "running" | "done" | "cancelled" | "interrupted";

export interface JobResultLine {
  itemId: string;
  title: string;
  status: "created" | "exists" | "waiting" | "error" | "refreshed" | "same";
  /** Set when the card waits for the server admin. */
  submissionId?: string;
  slug?: string;
  cardId?: string;
  message?: string;
  /** A free-source job: the draft it filled, to open on the Create page. */
  draftId?: string;
  prefill?: DraftPrefill;
  /** A free-source job: the files that did not download; the others went on. */
  failed?: FailedFile[];
  /** Nothing worked at all, and the job can be tried again. */
  canRetry?: boolean;
  /** A refreshed podcast card: how many episodes are new. */
  added?: number;
}

export interface FailedFile {
  title: string;
  message: string;
}

/** What a free source knew about the audio, to fill in the Create page. */
export interface DraftPrefill {
  title?: string;
  author?: string;
  description?: string;
  language?: string;
  coverUrl?: string | null;
  /** The draft was split off a card with "Pictures from track names" on; left out when off. */
  autoIcons?: boolean;
  category?: string;
  age?: string;
  /** The draft is a copy of a card; the fields below say what the original showed. */
  duplicate?: boolean;
  /** Tracks whose own split choice starts as true. */
  splitTracks?: string[];
  trackIcons?: { trackId: string; iconId: string; iconUrl: string }[];
  pieceIcons?: { trackId: string; start: number; end: number; iconId: string; iconUrl: string }[];
  /** The order of the card's tracks; null when it is the natural one. */
  order?: { trackId: string; start: number; end: number }[] | null;
}

/** A job as the list sends it (no results), or as one job's route sends it (with results). */
export interface CardJob {
  id: string;
  kind: JobKind;
  /** Where a "source" job gets its audio: librivox, archive, youtube, podcast or podcast-refresh. */
  sourceId?: string;
  status: JobStatus;
  total: number;
  done: number;
  counts: { created: number; exists: number; error: number; waiting?: number };
  createdAt: number;
  updatedAt?: number;
  finishedAt?: number | null;
  results?: JobResultLine[];
  /** A running job: why it is taking long. */
  note?: string;
}

export const JOBS_URL = "/api/admin/abs-import/jobs";
export const isRunning = (job: Pick<CardJob, "status">) => job.status === "running";

const endedAt = (job: CardJob) => job.finishedAt ?? job.updatedAt ?? job.createdAt;

/** The card was sent and now waits for the server admin. */
export const sentForApproval = (job: Pick<CardJob, "results">) => job.results?.[0]?.status === "waiting";

const hasWaiting = (job: CardJob) => !isRunning(job) && (job.counts.waiting ?? 0) > 0;

/** A job that ends with a draft to look over before the card is made. */
const makesDraft = (job: Pick<CardJob, "kind">) => job.kind === "source" || job.kind === "duplicate";

/** A finished job that is not running and went wrong (so it needs a look), or may be a source waiting for review. */
export const mayNeedAttention = (job: CardJob) => !isRunning(job) && (jobFailed(job) || hasWaiting(job) || (makesDraft(job) && job.status === "done" && job.counts.error === 0));

/** A finished job a person should still see: it failed, was sent for approval, or a free source is waiting for "Review and make". */
export const needsAttention = (job: CardJob) => !isRunning(job) && (jobFailed(job) || hasWaiting(job) || sourceDraft(job) !== null);

/** The in-progress strip: every running job (newest first), then finished jobs that may need attention (newest first), minus dismissed ones. */
export function stripJobs(jobs: readonly CardJob[], dismissed: ReadonlySet<string> = new Set(), keep: (job: CardJob) => boolean = needsAttention): CardJob[] {
  const running = jobs.filter(isRunning).sort((a, b) => b.createdAt - a.createdAt);
  const rest = jobs.filter((j) => !isRunning(j) && !dismissed.has(j.id) && keep(j)).sort((a, b) => endedAt(b) - endedAt(a));
  return [...running, ...rest];
}

export const percentDone = (job: Pick<CardJob, "done" | "total">) => (job.total > 0 ? Math.max(0, Math.min(100, Math.round((job.done / job.total) * 100))) : 0);

const plural = (n: number, one: string, many = `${one}s`) => `${n} ${n === 1 ? one : many}`;

const isPodcast = (job: Pick<CardJob, "sourceId">) => job.sourceId === "podcast" || job.sourceId === "podcast-refresh";

/** What the job is, in a few words. A finished card names itself once its results are known. */
export function jobTitle(job: CardJob): string {
  if (job.kind === "create") {
    const first = job.results?.[0]?.title;
    return first ? `Card from audio: ${first}` : "Card from audio";
  }
  if (job.kind === "source") {
    const first = job.results?.[0]?.title;
    const from = job.sourceId === "youtube" ? "YouTube" : isPodcast(job) ? "Podcast" : "Free audio";
    return first || from; // the row already carries the kind as a label
  }
  if (job.kind === "original") {
    const first = job.results?.[0]?.title;
    return first ? `Book from a card: ${first}` : "Book from a card";
  }
  if (job.kind === "duplicate") {
    const first = job.results?.[0]?.title;
    return first ? `Copy of a card: ${first}` : "Copy of a card";
  }
  return "Import from Audiobookshelf";
}

/** The short label on a job row. */
export const jobKindLabel = (job: Pick<CardJob, "kind" | "sourceId">) =>
  job.kind === "create" ? "Create" : job.kind === "source" ? (job.sourceId === "youtube" ? "YouTube" : isPodcast(job) ? "Podcast" : "Free source") : job.kind === "original" ? "From a card" : job.kind === "duplicate" ? "Copy" : "Import";

/** The draft a finished free-source or copy job made, ready to review, or null. */
export function sourceDraft(job: Pick<CardJob, "kind" | "status" | "results">): { draftId: string; prefill: DraftPrefill } | null {
  if (!makesDraft(job) || job.status !== "done") return null;
  const line = job.results?.[0];
  return line?.status === "created" && line.draftId ? { draftId: line.draftId, prefill: line.prefill ?? {} } : null;
}

/** The files of a free-source job that did not download. */
export const failedFiles = (job: Pick<CardJob, "results">) => job.results?.[0]?.failed ?? [];

/** "2 of 8 files didn't download"; `total` counts the job's files and one step for putting them away. */
export function failedHeading(job: Pick<CardJob, "results" | "total">): string {
  const n = failedFiles(job).length;
  const of = job.total - 1;
  if (!n) return "";
  return of >= n ? `${n} of ${plural(of, "file")} didn't download` : `${plural(n, "file")} didn't download`;
}

/** What "try again" is offered for a finished free-source job: the failed files only, or everything, or nothing. */
export function retryLabel(job: Pick<CardJob, "kind" | "status" | "results">): string {
  if (job.kind !== "source" || isRunning(job)) return "";
  if (sourceDraft(job)) return failedFiles(job).length ? "Try those again" : "";
  return job.results?.[0]?.canRetry ? "Try again" : "";
}

export const retryUrl = (jobId: string) => `/api/admin/sources/jobs/${encodeURIComponent(jobId)}/retry`;

/** The progress line while it runs, or how it ended. */
export function jobStatusText(job: CardJob): string {
  if (job.kind === "create") {
    if (isRunning(job)) return job.total > 1 ? `Converting audio, ${job.done} of ${job.total - 1} tracks` : "Getting ready";
    if (job.status === "cancelled") return "Stopped. Your audio is kept, so you can try again.";
    if (job.status === "interrupted") return "Stopped early when the server restarted.";
    const line = job.results?.[0];
    if (line?.status === "created") return "Card ready";
    if (line?.status === "waiting") return "Sent for approval";
    return line?.message ? `Not made: ${line.message}` : job.counts.error ? "Not made" : "Done";
  }
  if (job.kind === "source") {
    if (isRunning(job)) return job.total > 1 ? `Downloading audio, ${job.done} of ${plural(job.total - 1, "file")}` : "Getting ready";
    if (job.status === "cancelled") return "Stopped. Nothing was kept.";
    if (job.status === "interrupted") return "Stopped early when the server restarted.";
    const line = job.results?.[0];
    if (line?.status === "created") return "Audio ready to review";
    if (line?.status === "refreshed") return `${line.added ?? 0} new ${line.added === 1 ? "episode" : "episodes"}`;
    if (line?.status === "same") return line.message || "No new episodes yet.";
    return line?.message ? `Not added: ${line.message}` : "Not added";
  }
  if (job.kind === "original") {
    if (isRunning(job)) return job.total > 1 ? `Downloading audio, ${job.done} of ${job.total - 1} tracks` : "Getting ready";
    if (job.status === "cancelled") return "Stopped. Nothing was kept.";
    if (job.status === "interrupted") return "Stopped early when the server restarted. Hold the card to your phone again, or paste its link again.";
    const line = job.results?.[0];
    if (line?.status === "created") return "Book ready";
    if (line?.status === "waiting") return "Sent for approval";
    return line?.message ? `Not added: ${line.message}` : "Not added";
  }
  if (job.kind === "duplicate") {
    if (isRunning(job)) return job.total > 1 ? `Copying audio, ${job.done} of ${plural(job.total - 1, "file")}` : "Getting ready";
    if (job.status === "cancelled") return "Stopped. Nothing was kept.";
    if (job.status === "interrupted") return "Stopped early when the server restarted.";
    const line = job.results?.[0];
    if (line?.status === "created") return "Copy ready";
    return line?.message ? `Not copied: ${line.message}` : "Not copied";
  }
  const { created, error } = job.counts;
  if (isRunning(job)) return `${job.done} of ${plural(job.total, "book")} done`;
  const made = `${plural(created, "card")} made`;
  const failed = error ? `, ${error} failed` : "";
  if (job.status === "cancelled") return `Stopped. ${made}${failed}.`;
  if (job.status === "interrupted") return `Stopped early. ${made}${failed}.`;
  return `${made}${failed}`;
}

/** The card to open when a job made exactly one. */
export function openableSlug(job: Pick<CardJob, "results">): string {
  const made = (job.results ?? []).filter((r) => r.status === "created" && r.slug);
  return made.length === 1 ? (made[0].slug as string) : "";
}

/** True when something went wrong that a person should read about. */
export const jobFailed = (job: CardJob) => !isRunning(job) && (job.counts.error > 0 || job.status === "interrupted");

/** The first error message in the results, or "". */
export const jobProblem = (job: Pick<CardJob, "results">) => (job.results ?? []).find((r) => r.status === "error" && r.message)?.message ?? "";
