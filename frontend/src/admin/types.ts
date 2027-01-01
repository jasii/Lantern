import type { CastDevice } from "../lib/cast";
import type { HouseholdRef, PickCard } from "../lib/types";

export interface Point {
  plays: number;
  listenSec: number;
}
export interface Group extends Point {
  key: string;
}
export type Status = "finished" | "partial" | "sampled";

/** A person's photo, else emoji; older data has neither and shows the first letter. */
export interface Picture {
  avatar?: string | null;
  avatarUrl?: string | null;
}

/** Server admins only: the family names of a person. Absent on an older server and for parents. */
export interface Families {
  families?: string[];
}

export interface PersonRow extends Point, Picture, Families {
  id: string;
  username: string;
  role: string;
  isActive: boolean;
  trend: number[];
  lastAt?: number;
}

export interface Analytics {
  summary: Point & { cards: number; daysActive: number; people: number; finishedPct: number | null };
  prior?: (Point & { cards: number }) | null;
  user?: ({ username: string; role: string; is_active: boolean; created_at: number } & Picture & Families) | null;
  rangeDays: number;
  totalPeople: number;
  bucketDays: number;
  series: (Point & { date: string })[];
  byWeekday: Point[];
  byHour: Point[];
  topCards: (Point & { key: string; title: string; coverUrl?: string; inLibrary: boolean })[];
  status: Record<Status, number>;
  clients: Group[];
  categories: Group[];
  people: PersonRow[];
}

export interface Play extends Families {
  slug: string;
  title: string;
  coverUrl?: string;
  inLibrary: boolean;
  startedAt: number;
  userId: string;
  username: string;
  client: string;
  device?: string;
  ip: string;
  listenSec: number;
  estimated?: boolean;
  progress: number | null;
  status: Status;
}
export interface History {
  plays: Play[];
  total: number;
  page: number;
  pages: number;
}

export interface Account {
  id: string;
  username: string;
  role: "admin" | "parent" | "kid";
  is_active: boolean;
  has_pin: boolean;
  max_volume: number;
  quiet_start?: string | null;
  quiet_end?: string | null;
  daily_limit_minutes?: number | null;
  require_approval?: number;
  age_filter?: number;
  avatar?: string | null;
  avatarUrl?: string | null;
  color?: string | null;
  /** The families this account is in, with its role in each. */
  households?: HouseholdRef[];
  created_at: number;
  /** Usage is null for another adult of the household, which a parent may not see. */
  lastSeenAt?: number | null;
  lastSeenApp?: string | null;
  lastSeenIp?: string | null;
  failedLogins7d?: number | null;
  listenSec: number | null;
  plays: number | null;
  apps: string[] | null;
}

/** GET /api/admin/users/{id}/options: what the page of one account needs besides the account. */
export interface AccountOptions {
  playerLayout: unknown;
  /** A child's family and what it has to choose from; null for an adult. */
  family: { name: string; castDevices: CastDevice[]; cards: PickCard[] } | null;
}

export interface Stream extends Families {
  user_id?: string;
  username: string;
  card_title: string;
  state: string;
  track_num: number;
  track_title: string;
  client_name?: string;
  device_id?: string;
  ip_address: string;
  position_sec: number;
  duration_sec: number;
}

export interface LibraryStats {
  totals: { cards: number; duration: number; avgDuration: number; size: number; tracks: number };
  recent?: { last7: number; last30: number };
  /** Cards with no category or language; the missing one is "". Absent on an older server. */
  missingDetails?: MissingDetails[];
  collections: { count: number; cardsIn: number; cardsOut: number };
  categories: { name: string; cards: number; tracks: number; duration: number; size: number }[];
  languages: { code: string; cards: number; duration: number }[];
  matrix: Record<string, Record<string, number>>;
  buckets: { label: string; cards: number; duration: number }[];
  longest: CardRef[];
  shortest: CardRef[];
  problems: { missingAudio: CardRef[]; zeroDuration: CardRef[]; missingCover: CardRef[] };
}
export interface MissingDetails extends CardRef {
  author: string;
  category: string;
  language: string;
}
export interface CardRef {
  slug: string;
  title: string;
  tracks: number;
  duration: number;
}

export interface Book {
  slug: string;
  title: string;
  author: string;
  cover?: string;
  thumb?: string;
}
export interface Collection {
  key: string;
  name: string;
  source: "auto" | "auto_override" | "manual";
  hidden?: boolean;
  slugs: string[];
  cards: Book[];
  coverUrl?: string | null;
  thumbUrl?: string | null;
  customArt?: boolean;
}
export interface Collections {
  collections: Collection[];
  library: Book[];
}
export interface Suggestion {
  id: number;
  kind: string;
  collection_name: string;
  reason?: string;
  cards: Book[];
}

export interface PendingCard {
  slug: string;
  title: string;
  author: string;
  coverUrl?: string;
  addedAt: number;
}
export interface Approvals {
  /** Kids who have "new cards need approval" turned on. */
  kids: number;
  cards: PendingCard[];
}

export interface DigestCard extends Point {
  key: string;
  title: string;
  coverUrl?: string;
  inLibrary: boolean;
}
export interface KidDigest extends Point, Picture, Families {
  id: string;
  username: string;
  empty: boolean;
  topCards: DigestCard[];
  newFavourites: DigestCard[];
  usualHour: number | null;
}
export interface Digest {
  since: number;
  kids: KidDigest[];
}
