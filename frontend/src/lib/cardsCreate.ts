/** Pure helpers for the "New card" page: tracks, validation, the make request and plain error text. */

import { networkMessage } from "../offline/reachability";
import type { DraftPrefill } from "./cardJobs";

export const AUDIO_EXTENSIONS = [".mp3", ".m4a", ".m4b", ".aac", ".ogg", ".opus", ".flac", ".wav"] as const;
/** For the file picker's `accept`. */
export const AUDIO_ACCEPT = [...AUDIO_EXTENSIONS, ".zip"].join(",");
/** The number icons are 1 to 100; a track further down the list has none of its own. */
export const NUMBER_ICON_MAX = 100;

export interface ServerTrack {
  id: string;
  name: string;
  /** Seconds. */
  duration: number;
  /** A guess from the file name, or the file's own title tag for a single file. */
  title: string;
  hasChapters: boolean;
  chapters: Chapter[];
  /** The chapters were set by a person, not read from the file. An older server leaves it out. */
  splitMarks?: boolean;
}

export interface Chapter {
  title: string;
  /** Seconds. */
  start: number;
  end: number;
}

export interface DraftCover {
  available: boolean;
  source: "upload" | "embedded" | null;
  /** The source an import took the "upload" picture from; null or missing for a picture a person sent. */
  from?: string | null;
  /** Which pictures the draft holds; an older server leaves them out. */
  upload?: boolean;
  embedded?: boolean;
  ai?: boolean;
}

export interface DraftReply {
  draftId: string;
  tracks: ServerTrack[];
  cover: DraftCover;
  /** Details the audio's source knew, or null. */
  prefill?: DraftPrefill | null;
  /** The audio came from a podcast, so the card can be refreshed later. */
  podcast?: boolean;
}

/** A track as the form holds it. `title` is what the person typed; `guess` is what the server suggested. */
export interface EditTrack {
  id: string;
  name: string;
  duration: number;
  guess: string;
  title: string;
  /** What splitting would cut at now: the file's chapters, or the person's marks. */
  chapters: Chapter[];
  /** The file's own chapters; empty when marks have replaced them before this page saw them. */
  fileChapters: Chapter[];
  splitMarks: boolean;
  /** This track's own choice; null follows "Split by chapters". */
  split: boolean | null;
  /** 1 to 100, or null for the number icon of the track's position. */
  iconNum: number | null;
  /** A picture chosen from the library; never together with `iconNum`. */
  picture?: { id: string; url: string } | null;
  /** What the person set for the tracks this file is split into, by `pieceKey`. */
  pieces?: PieceEdits;
}

/** What was set for one piece of a split file. A field left out is automatic. */
export interface PieceEdit {
  start: number;
  end: number;
  title?: string;
  iconNum?: number;
  iconId?: string;
  iconUrl?: string;
}

export type PieceEdits = Readonly<Record<string, PieceEdit>>;

/** One final track, as the order names it. */
export interface TrackRef {
  trackId: string;
  start: number;
  end: number;
}

/** The most tracks the server takes an order for; a card holds fewer. */
export const ORDER_MAX = 500;

/** A piece is known by where it starts and ends, so an edit never lands on another piece. */
export const pieceKey = (p: { start: number; end: number }) => `${Math.round(p.start * 1000)}-${Math.round(p.end * 1000)}`;

/** The most pieces the server takes for one file. */
export const PIECES_MAX = 500;

/** The edits as the server takes them. Over the limit, the ones matching `current` keys are kept first. */
export function piecesToSend(edits: PieceEdits | undefined, current: ReadonlySet<string> = new Set()) {
  let keys = Object.keys(edits ?? {});
  if (keys.length > PIECES_MAX) keys = [...keys.filter((k) => current.has(k)), ...keys.filter((k) => !current.has(k))].slice(0, PIECES_MAX);
  return keys.map((k) => {
    const e = edits![k];
    return { start: e.start, end: e.end, title: e.title?.trim() ?? "", iconNum: e.iconNum ?? null, iconId: e.iconId ?? null };
  });
}

const lower = (name: string) => name.toLowerCase();
const hasExtension = (name: string, list: readonly string[]) => list.some((ext) => lower(name).endsWith(ext));

/** An audio file or a .zip of audio: what the server takes. */
export const isAudioOrZip = (file: { name: string }) => hasExtension(file.name, AUDIO_EXTENSIONS) || lower(file.name).endsWith(".zip");

/** Files in the order a person expects: by name, with numbers read as numbers ("2" before "10"). */
export function sortFiles<T extends { name: string }>(files: readonly T[]): T[] {
  return [...files].sort((a, b) => a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: "base" }));
}

/** Splits a drop or pick into what to upload (sorted) and the names that are not audio. */
export function sortOutFiles<T extends { name: string }>(files: readonly T[]): { accepted: T[]; skipped: string[] } {
  const accepted = files.filter(isAudioOrZip);
  const skipped = files.filter((f) => !isAudioOrZip(f) && !f.name.startsWith(".")).map((f) => f.name);
  return { accepted: sortFiles(accepted), skipped };
}

/** What the server knows about a track's splitting, kept up to date on a track already in the list. */
function chapterFacts(t: ServerTrack, before?: EditTrack) {
  const splitMarks = !!t.splitMarks;
  return { chapters: t.chapters, splitMarks, fileChapters: splitMarks ? (before?.fileChapters ?? []) : t.chapters };
}

/** The tracks after the server sent its list: what is already here keeps its edits and place, new ones go last. */
export function mergeTracks(current: readonly EditTrack[], incoming: readonly ServerTrack[], removed: ReadonlySet<string> = new Set()): EditTrack[] {
  const sent = new Map(incoming.map((t) => [t.id, t]));
  const known = new Set(current.map((t) => t.id));
  const kept = current.map((t) => {
    const now = sent.get(t.id);
    return now ? { ...t, ...chapterFacts(now, t) } : t;
  });
  const added = incoming
    .filter((t) => !known.has(t.id) && !removed.has(t.id))
    .map<EditTrack>((t) => ({
      id: t.id,
      name: t.name,
      duration: t.duration,
      guess: t.title,
      title: t.title,
      ...chapterFacts(t),
      // Marks were saved to split the track, so a draft picked up again still does.
      split: t.splitMarks ? true : null,
      iconNum: null,
    }));
  return [...kept, ...added];
}

/** A duplicate's starting state on its tracks: which are split, and the icons the original card showed. */
export function withPrefill(tracks: readonly EditTrack[], prefill: DraftPrefill): EditTrack[] {
  const split = new Set(prefill.splitTracks);
  return tracks.map((t) => {
    const icon = prefill.trackIcons?.find((i) => i.trackId === t.id);
    const pieces = prefill.pieceIcons?.filter((i) => i.trackId === t.id) ?? [];
    return {
      ...t,
      split: split.has(t.id) ? true : t.split,
      ...(icon ? { iconNum: null, picture: { id: icon.iconId, url: icon.iconUrl } } : {}),
      ...(pieces.length ? { pieces: { ...t.pieces, ...Object.fromEntries(pieces.map((p) => [pieceKey(p), { start: p.start, end: p.end, iconId: p.iconId, iconUrl: p.iconUrl }])) } } : {}),
    };
  });
}

/** A copy of the list with the item at `from` moved to `to` (clamped); the same order when nothing moves. */
export function reorder<T>(list: readonly T[], from: number, to: number): T[] {
  const next = [...list];
  if (from < 0 || from >= next.length) return next;
  const target = Math.min(Math.max(to, 0), next.length - 1);
  if (target === from) return next;
  const [item] = next.splice(from, 1);
  next.splice(target, 0, item);
  return next;
}

export const totalDuration = (tracks: readonly { duration: number }[]) => tracks.reduce((sum, t) => sum + (t.duration || 0), 0);

/** "45 s", "3 min 20 s", "45 min", "1 h 5 min": a track or a whole card. */
export function durationText(seconds: number): string {
  const total = Math.max(0, Math.round(seconds || 0));
  if (total < 60) return `${total} s`;
  if (total < 600) return total % 60 ? `${Math.floor(total / 60)} min ${total % 60} s` : `${total / 60} min`;
  const minutes = Math.round(total / 60);
  const h = Math.floor(minutes / 60);
  const m = minutes % 60;
  return h ? `${h} h${m ? ` ${m} min` : ""}` : `${m} min`;
}

/** "480 KB", "12.4 MB", "1.2 GB". */
export function sizeText(bytes: number): string {
  if (bytes >= 1024 ** 3) return `${(bytes / 1024 ** 3).toFixed(1)} GB`;
  if (bytes >= 1024 ** 2) return `${(bytes / 1024 ** 2).toFixed(1)} MB`;
  return `${Math.max(1, Math.round(bytes / 1024))} KB`;
}

/** "1 track", "12 tracks". */
export const trackCount = (n: number) => `${n} ${n === 1 ? "track" : "tracks"}`;

/** Why "Make card" is off, in plain words, or "" when it is ready. */
export function makeBlocker(form: { title: string; tracks: number; uploading: boolean }): string {
  if (form.tracks === 0) return form.uploading ? "Wait for the audio to finish uploading" : "Add audio";
  if (!form.title.trim()) return "Add a title";
  if (form.uploading) return "Wait for the audio to finish uploading";
  return "";
}

/** The number a track shows by default: its place in the list, up to the last number icon. */
export const defaultIconNum = (position: number) => Math.min(position, NUMBER_ICON_MAX);

/** Which number icon a track shows: its own choice, else its position. */
export const shownIconNum = (track: Pick<EditTrack, "iconNum">, position: number) => track.iconNum ?? defaultIconNum(position);

export type CoverChoice = "auto" | "upload" | "embedded" | "ai" | "generated" | "none";

const PICTURE_FROM: Record<string, string> = {
  youtube: "Picture from YouTube",
  podcast: "Picture from the podcast",
  librivox: "Picture from LibriVox",
  archive: "Picture from the Internet Archive",
  card: "Picture from the original card",
};

/** What the draft's own picture is called: where an import got it, else "Your picture". */
export const pictureName = (cover: DraftCover): string => PICTURE_FROM[cover.from ?? ""] ?? "Your picture";

/** The `coverDraft` value for a choice; "auto" lets the server pick (uploaded, else from the audio, else generated). */
export const coverDraftOf = (choice: CoverChoice): Exclude<CoverChoice, "auto"> | null => (choice === "auto" ? null : choice);

export interface DetailsForm {
  title: string;
  author: string;
  category: string;
  age: string;
  language: string;
  description: string;
}

export interface MakeBody extends DetailsForm {
  tracks: { id: string; title: string; iconNum: number | null; iconId?: string; split: boolean | null; pieces?: ReturnType<typeof piecesToSend> }[];
  splitChapters: boolean;
  normalise: boolean;
  coverDraft: ReturnType<typeof coverDraftOf>;
  /** Only for a podcast: remember the card, so the newest episodes can be swapped in. */
  followPodcast?: boolean;
  /** Only with followPodcast: new episodes are swapped in without asking. Left out when off. */
  autoUpdate?: boolean;
  /** "Pictures from track names": left out when off. */
  autoIcons?: boolean;
  /** The order of the card's tracks, when the person changed it. */
  order?: TrackRef[];
}

/** The request that starts the make job. Text is trimmed; a track whose title was cleared keeps the guessed one. */
export function makeBody(form: DetailsForm, tracks: readonly EditTrack[], options: { splitChapters: boolean; normalise: boolean; cover: CoverChoice; followPodcast?: boolean; autoUpdate?: boolean; autoIcons?: boolean; current?: ReadonlySet<string>; order?: readonly TrackRef[] | null }): MakeBody {
  return {
    title: form.title.trim(),
    author: form.author.trim(),
    category: form.category.trim(),
    age: form.age.trim(),
    language: form.language.trim(),
    description: form.description.trim(),
    tracks: tracks.map((t) => {
      const pieces = (t.split ?? options.splitChapters) ? piecesToSend(t.pieces, options.current) : [];
      return { id: t.id, title: t.title.trim(), iconNum: t.iconNum, ...(t.picture ? { iconId: t.picture.id } : {}), split: t.split, ...(pieces.length ? { pieces } : {}) };
    }),
    splitChapters: options.splitChapters,
    normalise: options.normalise,
    coverDraft: coverDraftOf(options.cover),
    ...(options.autoIcons ? { autoIcons: true } : {}),
    ...(options.order?.length && tracks.some((t) => t.split ?? options.splitChapters) ? { order: options.order.slice(0, ORDER_MAX) } : {}),
    ...(options.followPodcast === undefined ? {} : { followPodcast: options.followPodcast }),
    ...(options.followPodcast && options.autoUpdate ? { autoUpdate: true } : {}),
  };
}

/** Whether a file has chapters of its own. */
export const hasFileChapters = (track: Pick<EditTrack, "fileChapters">) => track.fileChapters.length >= 2;

/** Whether any track is a file with chapters (the "Split by chapters" switch only matters then). */
export const anyChapters = (tracks: readonly Pick<EditTrack, "fileChapters">[]) => tracks.some(hasFileChapters);

/** A line for a failed upload that names the file. `detail` is the server's message when it sent one. */
export function uploadProblem(file: string, status: number, detail = ""): string {
  const said = detail.trim();
  switch (status) {
    case 0:
      return `${file}: ${networkMessage()}`;
    case 413:
      return `${file} is too big. A file can be up to 2 GB, and a card up to 4 GB and 300 files.`;
    case 415:
      return said && said.includes(file) ? said : `${file} is not an audio file Lantern can read.`;
    case 503:
      return "This server can't read audio yet because ffmpeg is missing. Ask whoever runs the server to install it.";
    case 401:
    case 403:
      return "You need to sign in as the server admin to make cards.";
    default:
      return said ? `${file}: ${said}` : `${file}: the upload failed. Try again.`;
  }
}

/** The server's `detail` out of a JSON error body, or "". FastAPI's validation errors send a list; those are not for people. */
export function errorDetail(body: unknown): string {
  if (body && typeof body === "object" && "detail" in body && typeof (body as { detail: unknown }).detail === "string") return (body as { detail: string }).detail;
  return "";
}

/** Uploading and parsing is the same for a new draft and for more files: the reply must have a draft id and a track list. */
export function readDraftReply(body: unknown): DraftReply | null {
  if (!body || typeof body !== "object") return null;
  const b = body as Partial<DraftReply>;
  if (typeof b.draftId !== "string" || !Array.isArray(b.tracks)) return null;
  return { draftId: b.draftId, tracks: b.tracks, cover: b.cover ?? { available: false, source: null }, prefill: b.prefill ?? null, ...(b.podcast === undefined ? {} : { podcast: !!b.podcast }) };
}
