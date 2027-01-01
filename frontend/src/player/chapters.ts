import type { Card, Track } from "../lib/types";

/**
 * Chapter tracks: a book that is one big file with chapters is shown as one track per chapter. Every chapter
 * track points at the same file URL and carries `startSec` / `endSec` marks, so the player seeks inside one
 * file instead of loading a new one. Tracks without marks (archive cards, one file per chapter) play whole.
 */

/** Closer than this to a chapter's end counts as the end (the audio clock ticks a few times a second). */
export const END_SLACK = 0.05;

export const isChapter = (track: Track | undefined): boolean => !!track && typeof track.startSec === "number" && track.startSec >= 0;

/** Where in the file this track begins. */
export const trackStart = (track: Track | undefined): number => (isChapter(track) ? track!.startSec! : 0);

/** Where in the file this track ends, or null when it plays to the end of the file. */
export function trackEnd(track: Track | undefined): number | null {
  if (!isChapter(track) || typeof track!.endSec !== "number" || track!.endSec <= track!.startSec!) return null;
  return track!.endSec;
}

/** Position in the file -> position in the track (never negative, never past the chapter). */
export function toTrackTime(track: Track | undefined, fileTime: number): number {
  const rel = Math.max(0, fileTime - trackStart(track));
  const end = trackEnd(track);
  return end === null ? rel : Math.min(rel, end - trackStart(track));
}

/** Position in the track -> position in the file. */
export function toFileTime(track: Track | undefined, trackTime: number): number {
  const rel = Math.max(0, trackTime);
  const end = trackEnd(track);
  const within = end === null ? rel : Math.min(rel, end - trackStart(track));
  return trackStart(track) + within;
}

/** Length of the track: the chapter's length, else the file's duration (when the audio knows it) or the card's value. */
export function trackLength(track: Track | undefined, audioDuration: number): number {
  const end = trackEnd(track);
  if (end !== null) return end - trackStart(track);
  return audioDuration > 0 && Number.isFinite(audioDuration) ? audioDuration : track?.duration || 0;
}

/** True once the file position has reached the end of this chapter. A track without a mark never ends this way. */
export function chapterEnded(track: Track | undefined, fileTime: number): boolean {
  const end = trackEnd(track);
  return end !== null && fileTime >= end - END_SLACK;
}

/** Seconds of the file until the chapter ends, or null when it plays to the end of the file. */
export function untilChapterEnd(track: Track | undefined, fileTime: number): number | null {
  const end = trackEnd(track);
  return end === null ? null : Math.max(0, end - fileTime);
}

/** Two tracks in one file: the next chapter starts where this one ends, so moving on needs no seek. */
export function followsDirectly(from: Track | undefined, to: Track | undefined): boolean {
  const end = trackEnd(from);
  if (end === null || !isChapter(to) || !from || !to || from.audioUrl !== to.audioUrl) return false;
  return Math.abs(trackStart(to) - end) < 0.5;
}

/** Where `old` is after its card was rearranged (`order[i]` is the old number of the i-th track), checked by length,
 * since a title may have been renamed in the same save. -1 when it can't be told. */
export function movedTrack(old: Track | undefined, next: Card, order: readonly number[]): number {
  if (!old) return -1;
  const same = (t: Track | undefined) => !!t && Math.abs(t.duration - old.duration) < 1;
  const at = order.indexOf(old.num);
  if (same(next.tracks[at])) return at;
  return next.tracks.findIndex((t) => same(t) && t.title === old.title);
}

/** The chapter that holds a file position, for a card that is one file, whatever order the chapters are in: the one
 * starting closest before it. -1 when the card has no chapters. */
export function chapterIndexAt(card: Card, fileTime: number): number {
  let found = -1;
  card.tracks.forEach((t, i) => {
    if (isChapter(t) && fileTime >= trackStart(t) - END_SLACK && (found < 0 || trackStart(t) >= trackStart(card.tracks[found]))) found = i;
  });
  return found;
}
