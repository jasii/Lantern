/** Pure helpers for splitting on the "New card" page: the plan request, what each row says, and the small hints. */

import { durationText, hasFileChapters, ORDER_MAX, piecesToSend, trackCount, type TrackRef, type CoverChoice, type DetailsForm, type DraftCover, type EditTrack } from "./cardsCreate";
import { clockText } from "./times";

/** One track the make job would write. */
export interface PlanPiece {
  trackId: string;
  title: string;
  start: number;
  end: number;
  /** The title without the piece's own: what an emptied name field goes back to. */
  guess: string;
  /** The title says nothing ("Part 3"), so it is worth naming from the audio. */
  unnamed: boolean;
  /** The picture the card will get when nothing was chosen for this track. */
  icon: { id: string; url: string } | null;
}

export interface Plan {
  tracks: PlanPiece[];
  total: number;
}

/** A plan with what an older server leaves out filled in. */
export const readPlanReply = (reply: Plan): Plan => ({
  ...reply,
  tracks: reply.tracks.map((p) => ({ ...p, guess: p.guess ?? p.title, unnamed: !!p.unnamed, icon: p.icon ?? null })),
});

/** A track this long is a book of its own when every file is. */
export const BOOK_SECONDS = 20 * 60;
/** The most files the server turns into cards of their own at once. */
const SEPARATE_MAX = 50;

/** Whether the make job splits this track. */
export const willSplit = (track: Pick<EditTrack, "split">, splitChapters: boolean) => track.split ?? splitChapters;

export const anySplit = (tracks: readonly Pick<EditTrack, "split">[], splitChapters: boolean) => tracks.some((t) => willSplit(t, splitChapters));

/** Only what changes titles, cuts or automatic pictures, so that nothing else asks for a new plan. */
export const planBody = (tracks: readonly EditTrack[], splitChapters: boolean, autoIcons = false, current: ReadonlySet<string> = new Set(), order: readonly TrackRef[] | null = null) => ({
  tracks: tracks.map((t) => {
    const split = willSplit(t, splitChapters);
    const pieces = split ? piecesToSend(t.pieces, current) : [];
    // A whole track's chosen picture is left out of the automatic ones for the pieces.
    const icon = split ? {} : { ...(t.iconNum === null ? {} : { iconNum: t.iconNum }), ...(t.picture ? { iconId: t.picture.id } : {}) };
    return { id: t.id, title: t.title.trim(), split: t.split, ...icon, ...(pieces.length ? { pieces } : {}) };
  }),
  splitChapters,
  ...(autoIcons ? { autoIcons: true } : {}),
  ...(order?.length && anySplit(tracks, splitChapters) ? { order: order.slice(0, ORDER_MAX) } : {}),
});

/** The end of a track's row: "3:12", "46 min, 9 chapters" or "6 tracks". `pieces` is from the plan (0 when unknown). */
export function trackTimeLabel(track: Pick<EditTrack, "duration" | "fileChapters" | "split">, splitChapters: boolean, pieces = 0): string {
  if (willSplit(track, splitChapters) && pieces > 1) return trackCount(pieces);
  if (hasFileChapters(track)) return `${durationText(track.duration)}, ${track.fileChapters.length} chapters`;
  return clockText(track.duration);
}

/** What the "Details" row says is filled in. */
export function detailsHint(form: Pick<DetailsForm, "category" | "age" | "language" | "description">): string {
  const age = form.age.trim();
  const said = [form.category.trim(), age && `ages ${age}`, form.language.trim()].filter(Boolean).join(", ");
  if (said) return said;
  return form.description.trim() ? "Description added" : "Category, age, language";
}

/** What the "Sound and splitting" row says is on. */
export function soundHint(options: { normalise: boolean; splitChapters: boolean; ownSplits: number }): string {
  const own = options.ownSplits ? `${options.ownSplits} ${options.ownSplits === 1 ? "track" : "tracks"} split` : "";
  const said = [options.normalise && "Loudness evened out", options.splitChapters ? "Split by chapters" : own].filter(Boolean).join(", ");
  return said || "Files kept as they are";
}

/** Two or more files, each long enough to be a book, and none taken off the card. */
export const looksLikeBooks = (tracks: readonly Pick<EditTrack, "duration">[], removed: number) =>
  removed === 0 && tracks.length >= 2 && tracks.length <= SEPARATE_MAX && tracks.every((t) => t.duration > BOOK_SECONDS);

/** The cover a choice ends up using: "auto" is the uploaded one, else the audio's, else one made from the title. */
export function usedCover(choice: CoverChoice, cover: DraftCover): Exclude<CoverChoice, "auto"> {
  if (choice !== "auto") return choice;
  return cover.available && cover.source ? cover.source : "generated";
}
