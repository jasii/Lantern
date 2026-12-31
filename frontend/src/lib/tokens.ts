export type TokenScope = "full" | "mcp";

export const SCOPE_LABELS: Record<TokenScope, string> = {
  full: "Everything",
  mcp: "AI assistant only",
};

/** The expiry choices when making a token; `days` null means it never expires. */
export const EXPIRY_OPTIONS: { key: string; label: string; days: number | null }[] = [
  { key: "30", label: "30 days", days: 30 },
  { key: "90", label: "90 days", days: 90 },
  { key: "365", label: "1 year", days: 365 },
  { key: "never", label: "Never", days: null },
];

export const DEFAULT_EXPIRY = "90";

const DATE = new Intl.DateTimeFormat("en-GB", { day: "numeric", month: "short", year: "numeric" });

/** "Expires 3 Mar 2027", "Expired", or "Never expires" (no expiry is an older token). */
export function expiryText(expiresAt: number | null | undefined, now = Date.now()): string {
  if (expiresAt == null) return "Never expires";
  if (expiresAt * 1000 <= now) return "Expired";
  return `Expires ${DATE.format(new Date(expiresAt * 1000))}`;
}

/** Tokens made before scopes existed have none: they work everywhere. */
export const scopeText = (scope: string | null | undefined): string => SCOPE_LABELS[(scope as TokenScope) ?? "full"] ?? SCOPE_LABELS.full;
