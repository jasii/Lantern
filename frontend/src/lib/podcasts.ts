/** Podcasts: search or open a feed, pick episodes, and keep a card up to date. The request shapes and the plain words. */
import { durationText } from "./cardsCreate";

export const PODCASTS_URL = "/api/admin/podcasts";
export const PODCAST_SEARCH_URL = `${PODCASTS_URL}/search`;
export const PODCAST_FEED_URL = `${PODCASTS_URL}/feed`;
export const PODCAST_IMPORT_URL = `${PODCASTS_URL}/import`;
export const podcastCardUrl = (slug: string) => `${PODCASTS_URL}/cards/${encodeURIComponent(slug)}`;
export const podcastSearchUrl = (q: string) => `${PODCAST_SEARCH_URL}?${new URLSearchParams({ q: q.trim() })}`;

export interface PodcastResult {
  id: string;
  feedUrl: string;
  title: string;
  author: string;
  coverUrl: string | null;
  episodeCount: number | null;
  language: string;
}

export interface Episode {
  id: string;
  title: string;
  /** Epoch seconds. */
  date: number | null;
  /** Seconds. */
  duration: number | null;
  size: number | null;
  description: string;
}

export interface PodcastFeed {
  title: string;
  author: string;
  description: string;
  language: string;
  coverUrl: string | null;
  /** Newest first. */
  episodes: Episode[];
  /** The list was cut short. */
  more: boolean;
}

export interface PodcastCard {
  follows: boolean;
  /** How many of the newest episodes the card holds. */
  keep: number;
  episodeCount: number;
  updatedAt: number | null;
  checkedAt: number | null;
  /** New episodes are swapped in without asking. */
  autoUpdate: boolean;
}

/** The most episodes one card takes. */
export const EPISODE_MAX = 50;
export const FULL_MESSAGE = `At most ${EPISODE_MAX} episodes on a card.`;
/** How many episodes are listed before "Show more". */
export const EPISODE_PAGE = 50;
/** Longer lists get a filter box. */
export const FILTER_OVER = 20;

/** Typed text that is a feed address, to open rather than search for. */
export const isFeedAddress = (text: string) => /^https?:\/\//i.test(text.trim());

/** Ticks or unticks an episode; a tick past the limit changes nothing. */
export function toggleEpisode(picked: ReadonlySet<string>, id: string, max = EPISODE_MAX): Set<string> {
  const next = new Set(picked);
  if (!next.delete(id) && next.size < max) next.add(id);
  return next;
}

/** The newest `n`; the list comes newest first. */
export const newestEpisodes = (episodes: readonly Episode[], n: number) => new Set(episodes.slice(0, Math.min(n, EPISODE_MAX)).map((e) => e.id));

export const episodeCountText = (n: number) => `${n} ${n === 1 ? "episode" : "episodes"}`;

/** "3 episodes, 1 h 12 min"; the length is left out when any picked one has none. */
export function pickedText(episodes: readonly Episode[], picked: ReadonlySet<string>): string {
  const chosen = episodes.filter((e) => picked.has(e.id));
  const known = chosen.length > 0 && chosen.every((e) => !!e.duration);
  return [episodeCountText(chosen.length), known ? durationText(chosen.reduce((sum, e) => sum + (e.duration ?? 0), 0)) : ""].filter(Boolean).join(", ");
}

/** The date and length under an episode's title. */
export function episodeMeta(episode: Pick<Episode, "date" | "duration">): string {
  const date = episode.date ? new Date(episode.date * 1000).toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" }) : "";
  return [date, episode.duration ? durationText(episode.duration) : ""].filter(Boolean).join(" · ");
}

export const filterEpisodes = (episodes: readonly Episode[], text: string) => {
  const want = text.trim().toLowerCase();
  return want ? episodes.filter((e) => e.title.toLowerCase().includes(want)) : [...episodes];
};

/** Words for a search or a feed that could not be read. `status` 0 means the request never got an answer. */
export function podcastProblem(status: number, detail = ""): string {
  if (status === 0) return "Couldn't reach the podcast. Try again.";
  if (detail) return detail;
  if (status === 400) return "Check the feed address.";
  if (status === 404) return "No episodes found there.";
  if (status === 422) return "That isn't a podcast feed";
  if (status >= 500) return "Couldn't reach the podcast. Try again.";
  return "That did not work. Try again.";
}

export const podcastEmptyMessage = (q: string) => `No podcasts found for "${q.trim()}". Try fewer or different words.`;

export const AUTO_LABEL = "Add new episodes automatically";
export const AUTO_HINT = "New episodes replace the oldest.";
export const refreshHint = (keep: number) => (keep === 1 ? "Swaps in the newest episode" : `Swaps in the newest ${keep} episodes`);
export const newEpisodesText = (added: number) => `${added} new ${added === 1 ? "episode" : "episodes"}`;
