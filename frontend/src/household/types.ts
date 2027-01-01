import type { CastMode } from "../lib/cast";
import type { ProfileRole } from "../lib/profiles";

/** A person in the active household, from GET /api/household. */
export interface Member {
  id: string;
  username: string;
  role: ProfileRole;
  avatar?: string | null;
  avatarUrl?: string | null;
  color?: string | null;
  is_active: number | boolean;
  has_pin: number | boolean;
  quiet_start?: string | null;
  quiet_end?: string | null;
  daily_limit_minutes?: number | null;
  require_approval?: number | boolean;
  age_filter?: number | boolean;
}

export interface HouseholdData {
  household: { id: string; name: string; ownerId: string; role: ProfileRole };
  members: Member[];
}

/** GET /api/household/children/{id}/rules */
export interface ChildRules {
  pin: boolean;
  /** A parent has set a password for Audiobookshelf apps. */
  hasAppPassword: boolean;
  dailyLimitMinutes: number | null;
  quietStart: string | null;
  quietEnd: string | null;
  requireApproval: boolean;
  /** "YYYY-MM-DD". */
  birthday: string | null;
  /** Only show books whose age range includes theirs. */
  ageFilter: boolean;
  storyLock: boolean;
  storyLockSlug: string | null;
  curated: boolean;
  /** What may be saved for offline listening: nothing, their shelf, only the books in offlineCards, or everything they can play. */
  offline: "off" | "shelf" | "picked" | "all";
  offlineCards: string[];
  /** Whether they may cast to speakers and TVs, and (for "chosen") to which of the family's devices. */
  castMode: CastMode;
  castDevices: string[];
  /** Whether they get the yearly Lantern Recap, and whether anyone can right now (the server admin turns it off for all, and it needs the AI). */
  recap: boolean;
  recapAvailable: boolean;
  avatar: string | null;
  avatarUrl?: string | null;
  color: string | null;
}

/** A pending invite as listed: the token is never in the list, only when it is made. */
export interface InviteRow {
  id: string;
  kind: "new_household" | "join_parent";
  householdId: string | null;
  /** The name a server admin preset for a "new_household" link; null otherwise. */
  householdName?: string | null;
  createdAt: number;
  expiresAt: number;
}

/** A household as the server admin sees it. */
export interface AdminHousehold {
  id: string;
  name: string;
  ownerId: string;
  ownerUsername: string | null;
  adults: number;
  children: number;
  createdAt: number;
}
