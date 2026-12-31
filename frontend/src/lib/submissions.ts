/** Cards a family sent for the main library, and the ones waiting for the server admin. */
export const FAMILY_SUBMISSIONS_URL = "/api/family/card-submissions";
export const ADMIN_SUBMISSIONS_URL = "/api/admin/card-submissions";
export const MAX_REASON = 300;

export type SubmissionKind = "original" | "create" | "share";
export type SubmissionStatus = "waiting" | "approved" | "declined";

export interface Submission {
  id: string;
  kind: SubmissionKind;
  cardId: string;
  title: string;
  author: string;
  tracks: number;
  seconds: number;
  bytes: number;
  status: SubmissionStatus;
  createdAt: number;
  reason?: string;
  decidedAt?: number | null;
  slug?: string | null;
}

export interface WaitingCard extends Submission {
  household: { id: string; name: string } | null;
  submittedBy: { id: string; name: string } | null;
  trackList: { n: number; title: string; seconds: number }[];
  coverUrl: string;
}

/** A request to share a book has no title until it is approved. */
export const submissionTitle = (s: Pick<Submission, "title">): string => s.title.trim() || "Original card";

export const statusText = (status: SubmissionStatus): string =>
  status === "approved" ? "Added" : status === "declined" ? "Not added" : "Waiting for approval";

/** "Sam, Smith family", leaving out whatever is not known. */
export const senderText = (s: Pick<WaitingCard, "household" | "submittedBy">): string =>
  [s.submittedBy?.name, s.household?.name].filter(Boolean).join(", ") || "Unknown sender";

export const reviewAudioUrl = (id: string, n: number): string => `${ADMIN_SUBMISSIONS_URL}/${encodeURIComponent(id)}/tracks/${n}/audio`;
