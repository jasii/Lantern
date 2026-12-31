/** YouTube audio (server admin only): paste a link, pick videos, get the audio. The request shapes and the plain words. */
import { durationText } from "./cardsCreate";

export const YOUTUBE_URL = "/api/admin/youtube";
export const YOUTUBE_STATUS_URL = `${YOUTUBE_URL}/status`;
export const YOUTUBE_LIST_URL = `${YOUTUBE_URL}/list`;
export const YOUTUBE_IMPORT_URL = `${YOUTUBE_URL}/import`;
export const YOUTUBE_UPDATE_URL = `${YOUTUBE_URL}/update`;
export const YOUTUBE_ROLLBACK_URL = `${YOUTUBE_URL}/rollback`;
export const YOUTUBE_AUTO_UPDATE_URL = `${YOUTUBE_URL}/auto-update`;

export interface YoutubeStatus {
  /** The server has a helper set up; without it nothing about YouTube is shown. */
  configured: boolean;
  /** The helper answered just now. */
  available: boolean;
  version: string | null;
  latest: string | null;
  /** Epoch seconds. */
  checkedAt: number | null;
  updatedAt: number | null;
  autoUpdate: boolean | null;
  /** The version before this one, to go back to. */
  previous: string | null;
  busy: "update" | "rollback" | null;
  problem: string | null;
  blockedUntil: number | null;
}

export interface Video {
  id: string;
  title: string;
  author: string;
  /** Seconds. */
  duration: number | null;
  available: boolean;
  /** Why it can't be had. */
  reason: string | null;
}

export interface VideoListing {
  kind: "video" | "playlist";
  title: string;
  author: string;
  description: string;
  coverUrl: string | null;
  videos: Video[];
  /** The list was cut short. */
  more: boolean;
}

/** The most videos one card takes, which is also the most that are listed. */
export const VIDEO_MAX = 300;
/** A list no longer than this starts with every video ticked. */
export const TICK_ALL_UP_TO = 50;
export const MORE_MESSAGE = `Showing the first ${VIDEO_MAX}.`;
export const NOT_RUNNING = "yt-dlp isn't running.";

export const availableIds = (videos: readonly Video[]) => videos.filter((v) => v.available).slice(0, VIDEO_MAX).map((v) => v.id);

/** What is ticked when the list appears. */
export const firstPicked = (videos: readonly Video[]) => (videos.length <= TICK_ALL_UP_TO ? availableIds(videos) : []);

export const videoCountText = (n: number) => `${n} ${n === 1 ? "video" : "videos"}`;

/** "12 videos, 48 min"; the length is left out when any picked one has none. */
export function pickedVideosText(videos: readonly Video[], picked: ReadonlySet<string>): string {
  const chosen = videos.filter((v) => picked.has(v.id));
  const known = chosen.length > 0 && chosen.every((v) => !!v.duration);
  return [videoCountText(chosen.length), known ? durationText(chosen.reduce((sum, v) => sum + (v.duration ?? 0), 0)) : ""].filter(Boolean).join(", ");
}

/** The line under a video's title. */
export const videoMeta = (video: Video) => [video.duration ? durationText(video.duration) : "", video.available ? "" : video.reason || "Not available"].filter(Boolean).join(" · ");

/** Words for a link that could not be looked up. `status` 0 means the request never got an answer. */
export function youtubeProblem(status: number, detail = ""): string {
  if (status === 0) return "Couldn't reach the server. Try again.";
  if (detail) return detail;
  if (status === 400) return "That isn't a YouTube link";
  if (status === 404) return "Nothing found there.";
  if (status === 503) return NOT_RUNNING;
  return "That did not work. Try again.";
}
