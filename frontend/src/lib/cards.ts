import { formatBytes, formatTime } from "./format";
import type { AgeShelf } from "./libraryResponse";
import type { Card, User } from "./types";

export const DEFAULT_ICON = "/assets/icon.svg";

export const titleOf = (c: Pick<Card, "card" | "archiveName">) => c.card?.Title || c.archiveName;
export const thumbOf = (c: Card) => c.thumbUrl || c.coverUrl || DEFAULT_ICON;
export const coverDownloadName = (c: Card) => `${titleOf(c).replace(/[\\/:*?"<>|]+/g, "_").trim() || c.slug}.jpg`;
export const categoryOf = (c: Card) => (c.card?.Category || "").trim().toLowerCase();
export const tracksDuration = (c: Card) => c.tracks.reduce((sum, t) => sum + (t.duration || 0), 0);
export const trackIcon = (c: Card, index: number) => c.tracks[index]?.iconUrl || c.thumbUrl || c.coverUrl || DEFAULT_ICON;

export function normalizeLanguages(raw: string | undefined): string[] {
  const codes = String(raw || "")
    .replace(/[\[\]'"]/g, "")
    .split(/[\s,;/]+/)
    .map((t) => t.trim().toLowerCase())
    .filter(Boolean)
    .map((t) => {
      if (t === "english") return "en";
      if (["spanish", "español", "espanol"].includes(t)) return "es";
      return t.split(/[-_]/)[0];
    })
    .filter(Boolean);
  return [...new Set(codes)];
}

export const languageLabel = (code: string) =>
  code === "en" ? "English" : code === "es" ? "Spanish" : code.toUpperCase();

export const AGE_GROUPS = [
  { id: "0-2", min: 0, max: 2 },
  { id: "3-5", min: 3, max: 5 },
  { id: "6-8", min: 6, max: 8 },
  { id: "9+", min: 9, max: Infinity },
] as const;

/** Reads an age range typed by an admin ("3-8", "Ages 4 to 7", "8+", "5"); null when it cannot be understood. */
export function parseAge(raw: string | undefined): { min: number; max: number } | null {
  const text = String(raw || "")
    .trim()
    .toLowerCase()
    .replace(/^ages?\s+/, "")
    .replace(/\s*(years?|yrs?)\b\.?(\s+old\b)?/g, "");
  const found = /^(\d+)(?:\s*(?:-|–|—|to)\s*(\d+)|\s*(\+|and (?:up|over|older)))?$/.exec(text);
  if (!found) return null;
  const [, low, high, open] = found;
  const min = Number(low);
  const max = open ? Infinity : Number(high ?? low);
  return min <= max ? { min, max } : null;
}

/** The age groups a card's range overlaps. */
export function ageGroupsOf(card: Card): string[] {
  const age = parseAge(card.card?.AgeRange);
  return age ? AGE_GROUPS.filter((g) => age.min <= g.max && age.max >= g.min).map((g) => g.id) : [];
}

/** The age groups that at least one of the cards is in, youngest first. */
export function availableAges(cards: Card[]): string[] {
  const used = new Set(cards.flatMap(ageGroupsOf));
  return AGE_GROUPS.map((g) => g.id).filter((id) => used.has(id));
}

const pad = (n: number) => String(n).padStart(2, "0");

/** The local calendar date as "YYYY-MM-DD". */
export const localDate = (now: Date) => `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`;

/**
 * Whole years since a "YYYY-MM-DD" birthday, by the local date; null for no date, a broken one or a future one.
 * A 29 February birthday counts from 1 March in other years.
 */
export function ageOn(birthday: string, now: Date = new Date()): number | null {
  const today = localDate(now);
  const day = new Date(`${birthday}T00:00:00Z`);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(birthday) || Number.isNaN(day.getTime()) || day.toISOString().slice(0, 10) !== birthday) return null;
  if (birthday > today) return null;
  return Number(today.slice(0, 4)) - Number(birthday.slice(0, 4)) - (today.slice(5) < birthday.slice(5) ? 1 : 0);
}

/** What the age filter does (or would do, while off) for a child of this age: how many books fit, and how many have no age to go by. */
export function ageLine(cards: Pick<Card, "card">[], age: number, filterOn: boolean): string {
  let fit = 0;
  let none = 0;
  for (const c of cards) {
    const range = parseAge(c.card?.AgeRange);
    if (!range) none++;
    else if (age >= range.min && age <= range.max) fit++;
  }
  const line = `Age ${age}: ${fit} ${fit === 1 ? "book fits" : "books fit"}.`;
  if (!none) return line;
  const hidden = !filterOn ? "would be hidden" : none === 1 ? "is hidden" : "are hidden";
  return `${line} ${none} ${none === 1 ? "has" : "have"} no age and ${hidden}.`;
}

// FNV-1a with a final mix, so that slugs differing by one letter still land far apart.
function hash(text: string): number {
  let h = 0x811c9dc5;
  for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 0x01000193);
  h = Math.imul(h ^ (h >>> 16), 0x85ebca6b);
  h = Math.imul(h ^ (h >>> 13), 0xc2b2ae35);
  return (h ^ (h >>> 16)) >>> 0;
}

/** A mixed-up order that depends only on the seed and each slug, so adding or removing a card moves no other. */
export function shuffled(cards: Card[], seed: string): Card[] {
  return cards
    .map((card) => ({ card, key: hash(`${seed}\n${card.slug}`) }))
    .sort((a, b) => a.key - b.key || a.card.slug.localeCompare(b.card.slug))
    .map((x) => x.card);
}

// New on every page load; with the date added, a tablet left open gets a new order the next day.
const pageSeed = Math.random().toString(36).slice(2);
export const shelfSeed = (now: Date = new Date()) => `${pageSeed} ${localDate(now)}`;

/** One child's books for their age, shuffled. Each child's order is their own. */
export function ageShelfCards(shelf: AgeShelf, cards: Card[], seed: string): Card[] {
  const slugs = new Set(shelf.slugs);
  return shuffled(cards.filter((c) => slugs.has(c.slug)), `${seed} ${shelf.childId}`);
}

/** Started and not finished: past the first half minute of track 1, or on a later track. */
export function isInProgress({ progress: p }: Card): boolean {
  if (!p || p.is_finished) return false;
  return p.track_num > 1 || p.position_sec >= 30;
}

/** How far through an in-progress card the listener is, and the seconds left. */
export function progressInfo(item: Card) {
  const p = item.progress;
  const total = tracksDuration(item) || item.totalDuration || p?.total_sec || 0;
  let listened = p?.position_sec || 0;
  item.tracks.forEach((t, i) => {
    if (p && (t.num ?? i + 1) < p.track_num) listened += t.duration || 0;
  });
  listened = Math.max(0, Math.min(total, listened));
  return { fraction: total > 0 ? listened / total : 0, left: total - listened };
}

/** Where playback of a card should start. */
export function resumePoint(item: Card) {
  if (isInProgress(item)) {
    const index = item.tracks.findIndex((t) => t.num === item.progress!.track_num);
    if (index >= 0) return { index, position: item.progress!.position_sec || 0 };
  }
  return { index: 0, position: 0 };
}

// ---------- library filtering ----------
export const SORTS = {
  title: "Sort: Title",
  most_played: "Sort: Most Played",
  recent: "Sort: Recently Played",
  duration: "Sort: Longest",
} as const;
export type SortKey = keyof typeof SORTS;

export interface Filters {
  category: string;
  collection: string;
  language: string;
  age: string;
  sort: SortKey;
  query: string;
  page: number;
}

export const byTitle = (a: Card, b: Card) => (a.card?.Title || "").localeCompare(b.card?.Title || "");
export const byLastPlayed = (a: Card, b: Card) => (b.progress?.updated_at || 0) - (a.progress?.updated_at || 0);

const COMPARE: Record<SortKey, (a: Card, b: Card) => number> = {
  title: byTitle,
  most_played: (a, b) => (b.stats?.total_listen_sec || 0) - (a.stats?.total_listen_sec || 0),
  recent: byLastPlayed,
  duration: (a, b) => (b.totalDuration || 0) - (a.totalDuration || 0),
};

// Built once per card object, so typing in the search box does not rebuild every string.
const haystacks = new WeakMap<Card, string>();
function haystack(c: Card): string {
  let text = haystacks.get(c);
  if (text === undefined) {
    const m = c.card;
    text = [m?.Title, m?.Author, m?.Description, m?.CardID, c.archiveName, ...c.tracks.map((t) => t.title), ...(c.collections || [])]
      .filter(Boolean)
      .join("\n")
      .toLowerCase();
    haystacks.set(c, text);
  }
  return text;
}

export function filterCards(cards: Card[], f: Filters): Card[] {
  const q = f.query.trim().toLowerCase();
  return cards
    .filter((c) => {
      if (f.category === "up_next") {
        if (!c.inUpNext) return false;
      } else if (f.category === "collections") {
        const names = c.collections || [];
        if (f.collection ? !names.includes(f.collection) : !names.length) return false;
      } else if (f.category !== "all" && categoryOf(c) !== f.category) {
        return false;
      }
      if (f.language !== "all" && !normalizeLanguages(c.card?.Languages).includes(f.language)) return false;
      if (f.age !== "all" && !ageGroupsOf(c).includes(f.age)) return false;
      return !q || haystack(c).includes(q);
    })
    .sort(COMPARE[f.sort]);
}

/** "Recently added" only earns a row when the library is bigger than one screen of cards. */
export const RECENT_MIN_CARDS = 8;
export const showRecentlyAdded = (cardCount: number) => cardCount > RECENT_MIN_CARDS;

/** Stroke lengths for a progress ring of the given radius: the filled arc and the remaining gap. */
export function ringDash(fraction: number, radius: number): string {
  const circumference = 2 * Math.PI * radius;
  const filled = Math.max(0, Math.min(1, Number.isFinite(fraction) ? fraction : 0)) * circumference;
  return `${filled.toFixed(2)} ${(circumference - filled).toFixed(2)}`;
}

/** What the grid says when nothing matches: it repeats the search so the cause is clear. */
export function emptyMessage(query: string): string {
  const q = query.trim();
  return q ? `No cards match "${q}".` : "No matching cards found.";
}

/** An adult who belongs to no family sees no cards (only the server admin sees them all), so say why. */
export function inNoFamily(user: Pick<User, "role" | "serverAdmin" | "household">): boolean {
  return user.role !== "kid" && user.role !== "admin" && !user.serverAdmin && !user.household;
}

export const NO_FAMILY_MESSAGE = "You're not in a family yet. Ask a parent in the family to send you an invite.";

export interface InfoRow {
  label: string;
  value: string;
  /** Hidden from kids and locked sessions. */
  parentOnly: boolean;
}

/** The detail rows of the card info popup. Rows without a value are left out. */
export function infoRows(card: Card): InfoRow[] {
  const meta = card.card;
  const rows: [string, string | undefined, boolean][] = [
    ["Author", meta?.Author, false],
    ["Category", meta?.Category, false],
    ["Age", meta?.AgeRange, false],
    ["Languages", normalizeLanguages(meta?.Languages).map(languageLabel).join(", "), false],
    ["Tracks", `${card.tracks.length} · ${formatTime(tracksDuration(card))}`, false],
    ["Collections", card.collections?.join(", "), false],
    ["Added", card.addedAt ? new Date(card.addedAt * 1000).toLocaleDateString() : undefined, false],
    ["Version", meta?.Version, true],
    ["Card ID", meta?.CardID, true],
    ["Size", formatBytes(card.archiveSize), true],
  ];
  return rows.filter(([, value]) => value).map(([label, value, parentOnly]) => ({ label, value: value!, parentOnly }));
}

export const upNextLabel = (card: Card) => (card.inUpNext ? "Remove from Up Next" : "Add to Up Next");
