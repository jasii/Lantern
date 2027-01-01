export type RestReason = "quiet_hours" | "daily_limit";

/** Why listening is closed for a kid right now, and when it opens again (ISO time from the server). */
export interface Rest {
  reason: RestReason;
  until: string;
}

/** Reads the body of a "rest" 403 or the `rest` field of /api/auth/me. Anything else is not a rest. */
export function parseRest(data: unknown): Rest | null {
  const d = data as { reason?: unknown; until?: unknown } | null;
  if (!d || (d.reason !== "quiet_hours" && d.reason !== "daily_limit") || typeof d.until !== "string") return null;
  return Number.isNaN(Date.parse(d.until)) ? null : { reason: d.reason, until: d.until };
}

/** "7:00 AM", "tomorrow at 7:00 AM", or a weekday when it is further away. */
export function whenOpens(until: string, now: Date = new Date(), locale?: string): string {
  const at = new Date(until);
  const clock = at.toLocaleTimeString(locale, { hour: "numeric", minute: "2-digit" });
  const startOfDay = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const days = Math.round((startOfDay(at) - startOfDay(now)) / 86_400_000);
  if (days <= 0) return clock;
  if (days === 1) return `tomorrow at ${clock}`;
  return `${at.toLocaleDateString(locale, { weekday: "long" })} at ${clock}`;
}

export function restCopy(rest: Rest, now: Date = new Date(), locale?: string) {
  const when = whenOpens(rest.until, now, locale);
  return rest.reason === "quiet_hours"
    ? { title: "Time to rest", message: `Stories are sleeping now. They wake up at ${when}.` }
    : { title: "That's enough for today", message: `You've listened a lot today. Stories are back ${when}.` };
}

/** Milliseconds until listening opens again, never negative. */
export function msUntilOpen(rest: Rest, now: Date = new Date()): number {
  return Math.max(0, Date.parse(rest.until) - now.getTime());
}

/** A short line for the accounts table, from the rules saved on an account. */
export function rulesSummary(rules: {
  quiet_start?: string | null;
  quiet_end?: string | null;
  daily_limit_minutes?: number | null;
  require_approval?: boolean | number;
  age_filter?: boolean | number;
}): string[] {
  const out: string[] = [];
  if (rules.quiet_start && rules.quiet_end) out.push(`Quiet ${rules.quiet_start} to ${rules.quiet_end}`);
  if (rules.daily_limit_minutes) out.push(`${rules.daily_limit_minutes} min a day`);
  if (rules.require_approval) out.push("New cards need approval");
  if (rules.age_filter) out.push("Books for their age");
  return out;
}
