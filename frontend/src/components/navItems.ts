import type { Route, View } from "../app/route";
import type { NavAccess } from "../lib/households";

export interface NavItem {
  target: View;
  label: string;
}

/** The top bar's links on wider screens; phones reach the same pages from the account menu. Family is for household adults; Admin is the server admin's; Cards is also for parents who may add cards. */
export function navItems(access: NavAccess, hasNowPlaying: boolean): NavItem[] {
  return [
    { target: "library", label: "Library" },
    ...(hasNowPlaying ? [{ target: "card" as View, label: "Now Playing" }] : []),
    ...(access.family ? [{ target: "family" as View, label: "Family" }] : []),
    ...(access.cards ? [{ target: "cards" as View, label: "Cards" }] : []),
    ...(access.admin ? [{ target: "admin" as View, label: "Admin" }] : []),
  ];
}

/** What pressing a nav item changes in the route. Cards opens where you left off, and its own item goes back to its start screen. Family always opens on the family, never on a child left half edited, and Admin never on an account. */
export function navPatch(target: View, current: View, nowPlayingSlug: string): Partial<Route> {
  if (target === "card") return { view: target, slug: nowPlayingSlug };
  if (target === "cards" && current === "cards") return { view: target, cardsPage: "" };
  if (target === "family") return { view: target, childId: "" };
  if (target === "admin") return { view: target, accountId: "", sharingId: "" };
  return { view: target };
}
