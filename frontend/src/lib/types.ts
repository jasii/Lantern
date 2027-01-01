import type { PlayerLayout } from "./playerLayout";
import type { Rest } from "./rest";

export interface HouseholdRef {
  id: string;
  name: string;
  role: "owner" | "parent" | "kid";
}

/** What choosing a child's books needs of a card. */
export type PickCard = Pick<Card, "slug" | "archiveName" | "coverUrl" | "thumbUrl" | "card"> & { tracks: Pick<Track, "num">[] };

/** What a parent set for this child; null for everyone else. */
export interface ChildRules {
  storyLock: boolean;
  storyLockSlug: string | null;
  curated: boolean;
  /** Whether casting is on for this child; the app hides its Cast button when it is "off". */
  castMode?: "off" | "chosen" | "any";
}

export interface ListeningFor {
  /** The adult's own account. */
  me: boolean;
  /** Ids of the children it counts for. */
  children: string[];
  /** Whether it also uses up those children's daily listening time. */
  usesDailyTime?: boolean;
}

export interface User {
  id: string;
  username: string;
  /** "admin" is the server admin; "parent" any other adult; "kid" a child. */
  role: "admin" | "parent" | "kid";
  serverAdmin?: boolean;
  /** The active household and the ones this adult belongs to. */
  household?: HouseholdRef | null;
  households?: HouseholdRef[];
  avatar?: string | null;
  avatarUrl?: string | null;
  color?: string | null;
  locked?: boolean;
  maxVolume?: number;
  hasBiometrics?: boolean;
  /** Every adult has a PIN; false only for an older account that never set one. */
  hasParentPin?: boolean;
  /** False when no PIN could unlock the device again, so locking is refused. */
  canLock?: boolean;
  /** This person closed the Support Lantern button in the account menu. */
  supportHidden?: boolean;
  /** A parent's PIN was just entered on this child's session, so the whole library may be browsed for a while. */
  parentUnlocked?: boolean;
  childRules?: ChildRules | null;
  /** Set when parent controls close listening for this kid right now. */
  rest?: Rest | null;
  /** How the player screen is laid out for this profile; older servers leave it out. */
  playerLayout?: PlayerLayout;
  /** Whose history and statistics an adult's own plays count for in the active family; null for a child, and older servers leave it out. */
  listeningFor?: ListeningFor | null;
  /** Whether this person may add cards to the library; older servers leave it out. */
  addCards?: "off" | "ask" | "auto";
}

export interface Track {
  num: number;
  title: string;
  duration: number;
  audioUrl: string;
  iconUrl?: string;
  /** The icon is the default number icon, not one an admin chose (so there is nothing to remove). */
  iconDefault?: boolean;
  /** A track of an ordinary card whose icon an admin picked; clearing it returns the card's own icon. */
  iconChosen?: boolean;
  /** Set when an admin renamed the track: the title it had before. */
  originalTitle?: string;
  /** Chapter tracks only: where this chapter begins and ends inside the file at `audioUrl`. */
  startSec?: number;
  endSec?: number;
}

export interface CardMeta {
  Title?: string;
  Author?: string;
  Description?: string;
  Category?: string;
  Languages?: string;
  AgeRange?: string;
  Version?: string;
  CardID?: string;
  /** When the tracks were last rearranged or refreshed. */
  TracksChangedAt?: string | number;
}

export interface Progress {
  track_num: number;
  position_sec: number;
  total_sec?: number;
  updated_at?: number;
  is_finished?: number | boolean;
}

export type ManifestTab = "manifest" | "playlist" | "card" | "tracks";

export interface Card {
  slug: string;
  archiveName: string;
  archiveSize: number;
  /** Empty while an admin has downloads turned off. */
  downloadUrl: string;
  /** Edits show on this uploaded card, so a download can include them; absent otherwise and on older servers. */
  hasEdits?: boolean;
  coverUrl?: string;
  thumbUrl?: string;
  /** "audiobookshelf" for cards streamed from Audiobookshelf; absent for uploaded cards. */
  source?: string;
  addedAt?: number;
  totalDuration?: number;
  card?: CardMeta;
  tracks: Track[];
  stats?: { total_listen_sec?: number };
  progress?: Progress | null;
  inUpNext?: boolean;
  /** Only on a curated child's session: whether the book is on the child's shelf. */
  onShelf?: boolean;
  collections?: string[];
  /** Not sent in the library list (ask /api/cards/{slug}/files); an older saved copy may still carry them. */
  manifest?: { files?: Record<string, unknown> };
  raw?: Partial<Record<ManifestTab, string>>;
}
