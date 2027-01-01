import type { ListenEvent, OfflineRules } from "./types";

/*
 * Pure logic for listening without a connection, the same rules as the Android app (OfflineLogic.kt):
 * quiet hours, the daily limit, story lock, and a manifest that expires for children.
 */

/** Listening done on this device: when a chunk began and how many seconds it covers. */
export interface ListenSpan {
  startedAt: number;
  seconds: number;
}

export type OfflineVerdict =
  | { kind: "allowed" }
  | { kind: "resting"; reason: "quiet_hours" | "daily_limit"; until: Date }
  /** A child's manifest is older than its `validUntil`: it must refresh before they can listen offline. */
  | { kind: "expired" };

const DAY_SEC = 86_400;

export function parseHhmm(value: string | null | undefined): number | null {
  const m = /^([01]?\d|2[0-3]):([0-5]\d)$/.exec((value ?? "").trim());
  return m ? Number(m[1]) * 60 + Number(m[2]) : null;
}

/** True when `minute` (of the day) falls inside start..end; the range may cross midnight. */
export function inQuietWindow(minute: number, start: number | null, end: number | null): boolean {
  if (start === null || end === null || start === end) return false;
  return start < end ? minute >= start && minute < end : minute >= start || minute < end;
}

/** The start of the server's local day that holds `nowSec`, from the manifest (rolling forward by whole days). */
export function dayStartAt(rules: OfflineRules, nowSec: number): number {
  const off = rules.utcOffsetMinutes * 60;
  const base = rules.todayStartsAt ?? Math.floor((rules.serverTime + off) / DAY_SEC) * DAY_SEC - off;
  return base + Math.max(0, Math.floor((nowSec - base) / DAY_SEC)) * DAY_SEC;
}

/**
 * Seconds of listening left today, or null when there is no daily limit. On the manifest's own day it is
 * `remainingTodaySeconds` minus what was listened since `serverTime`; on a later day the limit starts over.
 */
export function remainingNow(rules: OfflineRules, nowSec: number, spans: ListenSpan[]): number | null {
  const limit = rules.dailyLimitMinutes;
  if (!limit || limit <= 0) return null;
  const dayStart = dayStartAt(rules, nowSec);
  const manifestDay = rules.todayStartsAt ?? dayStartAt(rules, rules.serverTime);
  const sum = (from: number) => spans.filter((s) => s.startedAt >= from).reduce((a, s) => a + s.seconds, 0);
  const left =
    dayStart <= manifestDay ? (rules.remainingTodaySeconds ?? limit * 60) - sum(rules.serverTime) : limit * 60 - sum(dayStart);
  return Math.max(0, left);
}

/** May this person listen now without a connection? Adults always may. */
export function offlineVerdict(rules: OfflineRules, validUntil: number, adult: boolean, nowSec: number, spans: ListenSpan[]): OfflineVerdict {
  if (adult) return { kind: "allowed" };
  if (nowSec > validUntil) return { kind: "expired" };
  if (!rules.restricted) return { kind: "allowed" };
  const offsetSec = rules.utcOffsetMinutes * 60;
  const wallSec = nowSec + offsetSec; // the server's wall clock, read as if it were UTC
  const minute = Math.floor((((wallSec % DAY_SEC) + DAY_SEC) % DAY_SEC) / 60);
  const start = parseHhmm(rules.quietStart);
  const end = parseHhmm(rules.quietEnd);
  if (end !== null && inQuietWindow(minute, start, end)) {
    const dayWall = Math.floor(wallSec / DAY_SEC) * DAY_SEC;
    let untilWall = dayWall + end * 60;
    if (untilWall <= wallSec) untilWall += DAY_SEC;
    return { kind: "resting", reason: "quiet_hours", until: new Date((untilWall - offsetSec) * 1000) };
  }
  const left = remainingNow(rules, nowSec, spans);
  if (left !== null && left <= 0) {
    return { kind: "resting", reason: "daily_limit", until: new Date((dayStartAt(rules, nowSec) + DAY_SEC) * 1000) };
  }
  return { kind: "allowed" };
}

/** Story lock: a locked child plays that one book only (also offline). */
export function offlineCardAllowed(rules: OfflineRules, slug: string, adult: boolean): boolean {
  if (adult || !rules.restricted || !rules.storyLock) return true;
  return !!rules.storyLockSlug && rules.storyLockSlug === slug;
}

/** What the offline library shows: only saved books, and only the locked one under a story lock. */
export function offlineShelf<T extends { slug: string }>(cards: T[], rules: OfflineRules, adult: boolean): T[] {
  return cards.filter((c) => offlineCardAllowed(rules, c.slug, adult));
}

/** Whether "Save for offline" is offered: the manifest (what this person may keep) decides for a child. */
export function canSaveOffline(adult: boolean, mode: string | null | undefined, manifestSlugs: Set<string> | null, slug: string, rules?: OfflineRules | null): boolean {
  if (!adult && mode === "off") return false;
  if (!adult && rules && !offlineCardAllowed(rules, slug, false)) return false;
  if (manifestSlugs === null) return adult;
  return manifestSlugs.has(slug);
}

/** The listening spans stored events cover, for the daily-limit math. */
export const spansOf = (events: ListenEvent[]): ListenSpan[] => events.map((e) => ({ startedAt: e.startedAt, seconds: e.seconds }));

/** After a sync: downloads to delete and the ones to fetch again. `local` and `remote` map slug to card version. */
export function reconcile(local: Record<string, string>, remote: Record<string, string>): { remove: string[]; redownload: string[] } {
  const missing = Object.keys(local).filter((slug) => !(slug in remote));
  const changed = Object.keys(local).filter((slug) => slug in remote && remote[slug] !== local[slug]);
  return { remove: [...missing, ...changed], redownload: changed };
}

export const SYNC_BATCH = 500;

/** Cuts a list into batches the server accepts. */
export function batches<T>(items: T[], size = SYNC_BATCH): T[][] {
  const out: T[][] = [];
  for (let i = 0; i < items.length; i += size) out.push(items.slice(i, i + size));
  return out;
}
