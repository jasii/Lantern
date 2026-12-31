import type { Kid } from "./family";
import { httpErrorMessage, jsonBody } from "./api";
import { NetworkError, safeFetch } from "../offline/reachability";

export type ProfileRole = "owner" | "parent" | "kid";

/** One tile on the "Who's listening?" screen. */
export interface Profile extends Kid {
  role: ProfileRole;
  hasPin: boolean;
}

export const roleLabel = (role: ProfileRole | string): string =>
  role === "owner" ? "Owner" : role === "parent" ? "Parent" : "Child";

/** Adults first, then children; each group by name. The server sends this order already, but the picker must not depend on it. */
export function orderProfiles<T extends Pick<Profile, "username" | "role">>(profiles: T[]): T[] {
  const rank = (p: T) => (p.role === "kid" ? 1 : 0);
  return [...profiles].sort(
    (a, b) => rank(a) - rank(b) || a.username.localeCompare(b.username, undefined, { sensitivity: "base" }),
  );
}

/** "Try again in 3 min" from a Retry-After header (seconds); rounds up so it is never too short. */
export function retryAfterText(header: string | null | undefined): string {
  const seconds = Number(header);
  if (!header || !Number.isFinite(seconds) || seconds <= 0) return "Try again in a little while";
  return `Try again in ${Math.max(1, Math.ceil(seconds / 60))} min`;
}

/** What to tell the person after a refused PIN or switch. */
export function pinFailureText(status: number, detail: unknown, retryAfter: string | null): string {
  if (status === 429) return `Too many tries. ${retryAfterText(retryAfter)}`;
  if (typeof detail === "string" && detail) return detail;
  return status === 403 ? "Incorrect PIN" : "Couldn't do that. Try again.";
}

/** What to tell someone whose password sign-in was refused. */
export function signInFailureText(status: number, detail: unknown, retryAfter: string | null): string {
  if (status === 429) return pinFailureText(status, detail, retryAfter);
  // Children are refused with a friendly 403; show the server's words as they are.
  if (status === 403) return typeof detail === "string" && detail ? detail : "Couldn't sign in. Check your name and password.";
  // A 409 that is not a family question (those are handled before this) must never print an object.
  if (status === 409) {
    const message = (detail as { message?: unknown } | null)?.message;
    if (typeof detail === "string" && detail) return detail;
    if (typeof message === "string" && message) return message;
    return "Couldn't sign in. Try again.";
  }
  if (status === 413) return "That name or password is too long. Check it and try again.";
  if (status === 400 || status === 422) return "Check your name and password. One of them looks empty or too long.";
  if (status >= 500) return httpErrorMessage(status, { detail });
  return "Invalid username or password";
}

const AUTO_KEY = "lantern.autoProfile";

/** The profile this browser opens on its own (its PIN is still asked), or null. */
export function getAutoProfile(): string | null {
  try {
    return localStorage.getItem(AUTO_KEY) || null;
  } catch {
    return null;
  }
}

export function setAutoProfile(id: string | null) {
  try {
    if (id) localStorage.setItem(AUTO_KEY, id);
    else localStorage.removeItem(AUTO_KEY);
  } catch {
    // Storage can be off in private windows; auto sign-in is then simply unavailable.
  }
}

const PROFILES_OFF_KEY = "lantern.profilesOff";

/** Remember that someone chose "Stop showing profiles here", so the next sign-in doesn't turn them back on. */
export function setProfilesOff(off: boolean) {
  try {
    if (off) localStorage.setItem(PROFILES_OFF_KEY, "1");
    else localStorage.removeItem(PROFILES_OFF_KEY);
  } catch {
    // Storage can be off in private windows; the choice then lasts until the next sign-in.
  }
}

function profilesOff(): boolean {
  try {
    return localStorage.getItem(PROFILES_OFF_KEY) === "1";
  } catch {
    return false;
  }
}

/**
 * Profiles are on by default: call right after an adult signs in, while the server asks for no PIN. A browser that
 * already shows a family's profiles, or was told to stop, is left as it is. Never throws: signing in matters more.
 */
export async function showProfilesByDefault(): Promise<void> {
  if (profilesOff()) return;
  try {
    // Only a 401 says this is not a home device; any other failure could hide one that would be replaced.
    const res = await safeFetch("/api/auth/profiles", { credentials: "same-origin" });
    if (res.status !== 401) return;
    await safeFetch("/api/auth/family-device", { credentials: "same-origin", ...jsonBody("POST", {}) });
  } catch {
    // Settings still offers it.
  }
}

/**
 * The profiles this browser can show, or null when it isn't a home device (401). A plain fetch: a 401 here is an
 * answer, not an ended session. `error` is set when the server could not be reached, so a screen can offer "Try again".
 */
export async function loadProfilesChecked(): Promise<{ profiles: Profile[] | null; error: string }> {
  try {
    const res = await safeFetch("/api/auth/profiles", { credentials: "same-origin" });
    if (!res.ok) return { profiles: null, error: "" };
    return { profiles: orderProfiles(((await res.json()).profiles ?? []) as Profile[]), error: "" };
  } catch (err) {
    return { profiles: null, error: err instanceof NetworkError ? err.message : "" };
  }
}

export async function loadProfiles(): Promise<Profile[] | null> {
  return (await loadProfilesChecked()).profiles;
}
