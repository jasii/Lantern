import { httpErrorMessage } from "./api";

export const ORIGINAL_CARDS_URL = "/api/admin/original-cards";

export type OriginalCardStart =
  | { jobId: string; cardId: string }
  | { exists: true; cardId: string; slug: string; title: string }
  /** The family sent this card already and it is not decided yet. */
  | { exists: false; cardId: string; status: "waiting"; submissionId: string };

/** What to do with a successful answer: follow a job, show the book, or say it is waiting. */
export type Added = { jobId: string } | { slug: string; title: string } | { waiting: true };

export function startOutcome(started: OriginalCardStart): Added {
  if ("jobId" in started) return { jobId: started.jobId };
  return started.exists ? { slug: started.slug, title: started.title } : { waiting: true };
}

const MAX_LINK = 2048;
const SHARE_HOSTS = ["share.yoto.co", "www.share.yoto.co"];
const SHORT_HOSTS = ["yoto.io", "www.yoto.io"];
const ID = /^[A-Za-z0-9_-]{5}$/;

export function cardLink(text: string): string | null {
  let link = text.trim();
  if (!link || /\s/.test(link)) return null;
  if (!link.includes("://")) link = `https://${link}`;
  if (link.length > MAX_LINK) return null;
  const parts = /^https:\/\/([^/?#]*)(\/[^?#]*)\?([^#]*)(#.*)?$/i.exec(link);
  if (!parts) return null;
  const [, authority, path, query] = parts;
  const host = authority.toLowerCase();
  const id = SHARE_HOSTS.includes(host) ? (path.startsWith("/p/") ? path.slice(3) : "") : SHORT_HOSTS.includes(host) ? path.slice(1) : "";
  return query && ID.test(id) ? link : null;
}

export const looksLikeCardLink = (text: string) => cardLink(text) !== null;

export const NOT_A_LINK = "That doesn't look like a card's link. Copy the whole link, including everything after the question mark.";

/** Why the server didn't start. Status 0 means it was never reached. */
export function startProblem(status: number, detail?: unknown): string {
  if (status === 0) return "Couldn't reach the Lantern server. Check your connection and try again.";
  if (status === 404 || status === 405) return "Your Lantern server needs an update before it can add original cards.";
  return httpErrorMessage(status, { detail });
}

/** One record on a tag, as Web NFC gives it. */
export interface TagRecord {
  recordType: string;
  data?: DataView | null;
}

/** The first card link among a tag's web address records, or null. */
export function linkFromRecords(records: readonly TagRecord[]): string | null {
  for (const record of records) {
    if ((record.recordType !== "url" && record.recordType !== "absolute-url") || !record.data) continue;
    const link = cardLink(new TextDecoder().decode(record.data));
    if (link) return link;
  }
  return null;
}

export const NO_LINK_ON_TAG = "That tag has no card link on it. Try an original card.";

/** Why scanning couldn't start, from the browser's error name. */
export function scanProblem(name: string): string {
  if (name === "NotAllowedError") return "Lantern isn't allowed to use NFC. Allow it in your browser's site settings, then try again.";
  if (name === "NotSupportedError") return "This device can't scan cards. Paste the card's link instead.";
  if (name === "NotReadableError") return "Couldn't use NFC. Check that it is turned on, then try again.";
  return "Couldn't start scanning. Try again, or paste the card's link.";
}

export const READ_PROBLEM = "Couldn't read that card. Hold it still and try again.";
