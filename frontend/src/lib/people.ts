/** Server-admin screens list people from every family; a name alone can belong to two of them. */

/** The family names the server sent for a person, or "" when it sent none (older server, non-admin). */
export function familyText(families?: string[] | null): string {
  return Array.isArray(families) ? families.filter(Boolean).join(", ") : "";
}

/** What the sign-in screen should ask for next after a refused password. */
export type FamilyPrompt = { code: "family_required" | "family_ambiguous"; message: string };

/** Reads the 409 the server sends when more than one family has a person with this name and password. */
export function familyPrompt(status: number, detail: unknown): FamilyPrompt | null {
  if (status !== 409 || !detail || typeof detail !== "object") return null;
  const { code, message } = detail as { code?: unknown; message?: unknown };
  if (code === "family_required") {
    return { code, message: typeof message === "string" && message ? message : "Enter your family name too." };
  }
  if (code === "family_ambiguous") {
    return { code, message: typeof message === "string" && message ? message : "Ask your server admin for help signing in." };
  }
  return null;
}
