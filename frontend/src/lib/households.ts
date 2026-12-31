import { addCardsMode } from "./addCards";
import type { User } from "./types";

/** True for the server admin; the legacy "admin" role is the same thing. */
export const isServerAdmin = (user: Pick<User, "role" | "serverAdmin">): boolean => user.serverAdmin ?? user.role === "admin";

/** True for an owner or parent of the active household. */
export const isHouseholdAdult = (user: Pick<User, "household">): boolean =>
  user.household?.role === "owner" || user.household?.role === "parent";

export const isOwner = (user: Pick<User, "household">): boolean => user.household?.role === "owner";

/** What the navigation shows. Admin is the server admin's, Cards also a parent's whose family may add cards; Family is for the adults of a household. */
export interface NavAccess {
  cards: boolean;
  admin: boolean;
  family: boolean;
}

export const NO_ACCESS: NavAccess = { cards: false, admin: false, family: false };

/** `unlocked` is false while a child's profile is showing, whatever the account is. */
export function navAccess(user: Pick<User, "role" | "serverAdmin" | "household" | "addCards">, unlocked: boolean): NavAccess {
  if (!unlocked || user.role === "kid") return NO_ACCESS;
  const server = isServerAdmin(user);
  return { cards: addCardsMode(user) !== "off", admin: server, family: isHouseholdAdult(user) };
}

/** A daily limit in minutes as the hours and minutes the editor shows. Empty means no limit. */
export function splitLimit(minutes: number | null | undefined): { hours: string; minutes: string } {
  if (!minutes || minutes <= 0) return { hours: "", minutes: "" };
  return { hours: String(Math.floor(minutes / 60)), minutes: String(minutes % 60) };
}

/** Hours and minutes typed in the editor back to total minutes; null for no limit, NaN-safe. */
export function joinLimit(hours: string, minutes: string): number | null {
  const h = Math.max(0, Math.floor(Number(hours) || 0));
  const m = Math.max(0, Math.floor(Number(minutes) || 0));
  const total = h * 60 + m;
  return total > 0 ? total : null;
}

/** "2 h 30 min a day", "45 min a day", "1 h a day", or "No daily limit". */
export function limitText(minutes: number | null | undefined): string {
  if (!minutes || minutes <= 0) return "No daily limit";
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  return `${[h ? `${h} h` : "", m ? `${m} min` : ""].filter(Boolean).join(" ")} a day`;
}

/** The server accepts 1 to 1440 minutes a day. */
export const MAX_LIMIT_MINUTES = 1440;

/** A copy of the list with the item at `from` moved to `to` (clamped); the same list when nothing moves. */
export function moveItem<T>(list: readonly T[], from: number, to: number): T[] {
  const next = [...list];
  if (from < 0 || from >= next.length) return next;
  const target = Math.min(Math.max(to, 0), next.length - 1);
  if (target === from) return next;
  const [item] = next.splice(from, 1);
  next.splice(target, 0, item);
  return next;
}

/** Adds a slug at the end unless it is already there. */
export const addToList = (list: readonly string[], slug: string): string[] => (list.includes(slug) ? [...list] : [...list, slug]);

export const removeFromList = (list: readonly string[], slug: string): string[] => list.filter((s) => s !== slug);

/** The link an owner shares for an invite token. */
export function inviteUrl(origin: string, token: string): string {
  return `${origin.replace(/\/+$/, "")}/invite/${encodeURIComponent(token)}`;
}

/** The token in a path like /invite/<token>, or null when the path is not an invite page. */
export function inviteTokenFromPath(path: string): string | null {
  const match = /^\/invite\/([^/?#]+)\/?$/.exec(path);
  if (!match) return null;
  try {
    return decodeURIComponent(match[1]);
  } catch {
    return match[1];
  }
}

/** "Expires in 3 days" / "Expires today" for a pending invite, from epoch seconds. */
export function expiresText(expiresAt: number, nowMs: number = Date.now()): string {
  const days = Math.ceil((expiresAt * 1000 - nowMs) / 86_400_000);
  if (days <= 0) return "Expires today";
  return days === 1 ? "Expires in 1 day" : `Expires in ${days} days`;
}

/** Admin "new household" links that already name the household: it waits for its owner to open the link. */
export const waitingForOwner = <T extends { householdName?: string | null }>(invites: readonly T[]): T[] =>
  invites.filter((i) => !!i.householdName);

/** Admin "new household" links without a name: whoever opens one names their own household. */
export const unnamedInvites = <T extends { householdName?: string | null }>(invites: readonly T[]): T[] =>
  invites.filter((i) => !i.householdName);

/** Where a child's player layout is read and saved by an adult of their household. */
export const childLayoutUrl = (childId: string): string => `/api/household/children/${childId}/player-layout`;

/** Where the signed-in adult saves their own player layout. */
export const MY_LAYOUT_URL = "/api/me/player-layout";

/** Where the signed-in adult saves whose listening their own plays count for. */
export const MY_LISTENING_FOR_URL = "/api/me/listening-for";
