import type { AiSection } from "../lib/ai";
import { AGE_GROUPS, SORTS, type Filters, type SortKey } from "../lib/cards";

export const ADMIN_TABS = ["overview", "people", "history", "accounts", "library", "collections", "system"] as const;
export type AdminTab = (typeof ADMIN_TABS)[number];
export const FAMILY_TABS = ["children", "approvals", "listening", "account"] as const;
export type FamilyTab = (typeof FAMILY_TABS)[number];
/** Stands in for the child's id in the address of the page that adds one. */
export const NEW_CHILD = "new";
/** The same for the address of the page that adds an account. */
export const NEW_ACCOUNT = "new";
export type View = "library" | "card" | "cards" | "admin" | "family" | "settings";
/** "" is the Cards start screen. */
export const CARDS_PAGES = ["", "create", "import", "sources", "podcasts", "youtube", "original", "print"] as const;
export type CardsPage = (typeof CARDS_PAGES)[number];

/**
 * Everything the URL describes. Fields that the current view does not use are
 * kept, so going back to a view restores what was there.
 */
export interface Route {
  view: View;
  filters: Filters;
  slug: string;
  tab: AdminTab;
  familyTab: FamilyTab;
  /** The child being edited under Family, NEW_CHILD while adding one, or "". */
  childId: string;
  cardsPage: CardsPage;
  personId: string;
  /** The account being edited in Admin > Accounts, NEW_ACCOUNT while adding one, or "". */
  accountId: string;
  /** The family whose cards are being chosen in Admin > Accounts, or "". */
  sharingId: string;
  /** The setting to open in Admin > System, or "". */
  section: AiSection | "";
  recap: boolean;
}

export const DEFAULT_FILTERS: Filters = {
  category: "all",
  collection: "",
  language: "all",
  age: "all",
  sort: "title",
  query: "",
  page: 1,
};

export const DEFAULT_ROUTE: Route = {
  view: "library",
  filters: DEFAULT_FILTERS,
  slug: "",
  tab: "overview",
  familyTab: "children",
  childId: "",
  cardsPage: "",
  personId: "",
  accountId: "",
  sharingId: "",
  section: "",
  recap: false,
};

const decode = (s: string) => {
  try {
    return decodeURIComponent(s);
  } catch {
    return s;
  }
};

/** Hash routes: #/library?cat=..., #/card/<slug>, #/cards[/create|/import|/sources|/podcasts|/youtube|/original|/print], #/admin/<tab>, #/admin/people/<person>, #/admin/accounts/<account or "new">, #/admin/accounts/sharing/<family>, #/admin/system[/ai|/pictures], #/family/<tab>, #/family/children/<child or "new">, #/settings */
export function parseHash(hash: string, previous: Route = DEFAULT_ROUTE): Route {
  const [path, query = ""] = hash.replace(/^#\/?/, "").split("?");
  const [view = "library", first = "", second = "", third = ""] = path.split("/").filter(Boolean).map(decode);
  const p = new URLSearchParams(query);
  const route: Route = { ...previous, recap: p.has("recap") };

  if (view === "card" && first) return { ...route, view, slug: first };
  // #/upload was the page Cards replaced.
  if (view === "cards" || view === "upload") return { ...route, view: "cards", cardsPage: CARDS_PAGES.find((c) => c && c === first) ?? "" };
  if (view === "admin") {
    // Families had their own tab before they moved into Accounts.
    const tab = first === "households" ? "accounts" : ADMIN_TABS.find((t) => t === first) ?? "overview";
    const sharing = first === "accounts" && second === "sharing";
    return { ...route, view, tab, personId: tab === "people" ? second : "", accountId: first === "accounts" && !sharing ? second : "", sharingId: sharing ? third : "", section: tab === "system" && (second === "ai" || second === "pictures") ? second : "" };
  }
  if (view === "family") {
    const familyTab = FAMILY_TABS.find((t) => t === first) ?? "children";
    return { ...route, view, familyTab, childId: first === "children" ? second : "" };
  }
  if (view === "settings") return { ...route, view };
  const category = p.get("cat") || "all";
  const sort = p.get("sort") as SortKey;
  return {
    ...route,
    view: "library",
    filters: {
      category,
      collection: category === "collections" ? p.get("coll") || "" : "",
      language: p.get("lang") || "all",
      age: AGE_GROUPS.find((g) => g.id === p.get("age"))?.id ?? "all",
      sort: Object.hasOwn(SORTS, sort) ? sort : "title",
      query: p.get("q") || "",
      page: Math.max(1, parseInt(p.get("page") ?? "", 10) || 1),
    },
  };
}

export function toHash(r: Route): string {
  const p = new URLSearchParams();
  let path = `/${r.view}`;
  if (r.view === "card") path += `/${encodeURIComponent(r.slug)}`;
  else if (r.view === "cards") path += r.cardsPage ? `/${r.cardsPage}` : "";
  else if (r.view === "family") path += `/${r.familyTab}${r.familyTab === "children" && r.childId ? `/${encodeURIComponent(r.childId)}` : ""}`;
  else if (r.view === "admin") {
    const more = r.tab === "system" ? r.section : r.tab === "accounts" ? r.accountId : r.tab === "people" ? r.personId : "";
    path += `/${r.tab}${more ? `/${encodeURIComponent(more)}` : r.tab === "accounts" && r.sharingId ? `/sharing/${encodeURIComponent(r.sharingId)}` : ""}`;
  }
  else if (r.view === "library") {
    const f = r.filters;
    if (f.category !== "all") p.set("cat", f.category);
    if (f.collection) p.set("coll", f.collection);
    if (f.language !== "all") p.set("lang", f.language);
    if (f.age !== "all") p.set("age", f.age);
    if (f.sort !== "title") p.set("sort", f.sort);
    if (f.query.trim()) p.set("q", f.query);
    if (f.page > 1) p.set("page", String(f.page));
  }
  if (r.recap) p.set("recap", "1");
  const qs = p.toString();
  return `#${path}${qs ? `?${qs}` : ""}`;
}

/** Whether two routes show the same page. The recap only opens over one. */
export const samePage = (a: Route, b: Route) => toHash({ ...a, recap: false }) === toHash({ ...b, recap: false });
