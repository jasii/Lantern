/** Shapes of the server's offline manifest (`GET /api/offline/manifest` and `/api/offline/cards/{slug}`). */

export interface OfflineRules {
  restricted: boolean;
  dailyLimitMinutes: number | null;
  quietStart: string | null;
  quietEnd: string | null;
  storyLock: boolean;
  storyLockSlug: string | null;
  curated: boolean;
  remainingTodaySeconds: number | null;
  listenedTodaySeconds: number;
  serverTime: number;
  timezone?: string;
  utcOffsetMinutes: number;
  todayStartsAt?: number | null;
}

export interface ManifestFile {
  n: number;
  url: string;
  sizeBytes: number | null;
}

export interface ManifestTrack {
  n: number;
  title: string;
  url: string;
  duration: number;
  startSec: number | null;
  endSec: number | null;
  sizeBytes: number | null;
}

export interface ManifestCard {
  slug: string;
  cardId: string;
  title: string;
  author: string;
  /** Changes whenever the card's files, cover, title or chapters do. */
  version: string;
  coverUrl: string;
  sizeBytes: number | null;
  files: ManifestFile[];
  tracks: ManifestTrack[];
}

export interface Manifest {
  generatedAt: number;
  validUntil: number;
  rules: OfflineRules;
  offline: { mode: string; picked?: string[] };
  cards: ManifestCard[];
}

/** Listening done without a connection, sent to `POST /api/offline/sync`. Times are epoch seconds. */
export interface ListenEvent {
  id: string;
  slug: string;
  track: number;
  position: number;
  seconds: number;
  startedAt: number;
  endedAt: number;
}

/** What is stored for a card kept on this device. */
export interface SavedCard {
  slug: string;
  version: string;
  savedAt: number;
  /** Bytes of audio and cover actually stored. */
  bytes: number;
  card: ManifestCard;
}
