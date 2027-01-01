/** Pure helpers for the tracks a split file becomes: their edits, numbers, names, icons and naming from the audio. */

import { defaultIconNum, pieceKey, trackCount, type EditTrack, type PieceEdit, type PieceEdits } from "./cardsCreate";
import { willSplit, type Plan, type PlanPiece } from "./cardSplit";

/** Up to this many tracks, a split file starts opened. */
const OPEN_UP_TO = 30;

export const expandedByDefault = (choice: boolean | undefined, pieces: number) => choice ?? pieces <= OPEN_UP_TO;

export const showLabel = (open: boolean, pieces: number) => `${open ? "Hide" : "Show"} the ${trackCount(pieces)}`;

export type PieceChange = { title?: string; icon?: { iconNum: number | null; picture: { id: string; url: string } | null } };

/** The edits with one piece changed; an edit left with nothing in it is removed. */
export function editPiece(edits: PieceEdits | undefined, at: { start: number; end: number }, change: PieceChange): PieceEdits {
  const key = pieceKey(at);
  const next: PieceEdit = { ...edits?.[key], start: at.start, end: at.end };
  if (change.title !== undefined) next.title = change.title || undefined;
  if (change.icon) {
    next.iconNum = change.icon.iconNum ?? undefined;
    next.iconId = change.icon.picture?.id;
    next.iconUrl = change.icon.picture?.url;
  }
  const all = { ...edits };
  if (next.title || next.iconNum !== undefined || next.iconId) all[key] = next;
  else delete all[key];
  return all;
}

/** The plan's tracks of each file, in order. */
export function plannedByTrack(plan: Plan | null): Map<string, PlanPiece[]> {
  const by = new Map<string, PlanPiece[]>();
  for (const p of plan?.tracks ?? []) {
    const list = by.get(p.trackId);
    if (list) list.push(p);
    else by.set(p.trackId, [p]);
  }
  // The plan follows the card's order; a file's own pieces go by time.
  for (const list of by.values()) list.sort((a, b) => a.start - b.start);
  return by;
}

export interface FilePlace {
  /** The number of this file's first track among all the card's tracks. */
  number: number;
  /** The tracks it is split into, or null while it stays one. */
  pieces: PlanPiece[] | null;
}

export function places(tracks: readonly EditTrack[], splitChapters: boolean, planned: ReadonlyMap<string, PlanPiece[]>): FilePlace[] {
  let number = 1;
  return tracks.map((t) => {
    const list = willSplit(t, splitChapters) ? planned.get(t.id) : undefined;
    const pieces = list && list.length > 1 ? list : null;
    const place = { number, pieces };
    number += pieces ? pieces.length : 1;
    return place;
  });
}

/** The name a piece has now. The plan's `title` may lag behind the typing, so it is not used. */
export const pieceName = (piece: PlanPiece, edit: PieceEdit | undefined) => edit?.title?.trim() || piece.guess;

/** What a piece's icon button shows: the chosen picture or number, the matched picture, else its place. */
export function pieceIcon(piece: PlanPiece, edit: PieceEdit | undefined, number: number, fromNames: boolean): { picture?: string; num: number } {
  const num = edit?.iconNum ?? defaultIconNum(number);
  if (edit?.iconUrl) return { picture: edit.iconUrl, num };
  if (edit?.iconNum !== undefined) return { num };
  return { picture: fromNames ? piece.icon?.url : undefined, num };
}

/** A file that "splits" into one track stays whole, so the picture the card will give it comes from the plan. */
export function withPlanPictures(tracks: readonly EditTrack[], splitChapters: boolean, planned: ReadonlyMap<string, PlanPiece[]>, matched: ReadonlyMap<string, { id: string; url: string }>) {
  const all = new Map(matched);
  for (const t of tracks) {
    const list = planned.get(t.id);
    if (willSplit(t, splitChapters) && list?.length === 1 && list[0].icon && t.iconNum === null && !t.picture) all.set(t.id, list[0].icon);
  }
  return all;
}

/** "Pictures for 7 of 12 tracks", counted over the card's final tracks. */
export function pictureCounts(tracks: readonly EditTrack[], at: readonly FilePlace[], matched: ReadonlyMap<string, unknown>) {
  let found = 0;
  let of = 0;
  tracks.forEach((t, i) => {
    const pieces = at[i].pieces;
    of += pieces ? pieces.length : 1;
    if (!pieces) found += t.picture || matched.has(t.id) ? 1 : 0;
    else found += pieces.filter((p) => pieceIcon(p, t.pieces?.[pieceKey(p)], 1, true).picture).length;
  });
  return { found, of };
}

export interface ToName {
  key: string;
  piece: PlanPiece;
  number: number;
}

/** The pieces whose name says nothing and that the person hasn't named. */
export const toName = (pieces: readonly { piece: PlanPiece; number: number }[], edits: PieceEdits | undefined): ToName[] =>
  pieces.map(({ piece, number }) => ({ key: pieceKey(piece), piece, number })).filter((w) => w.piece.unnamed && !edits?.[w.key]?.title?.trim());

export const NAMING_NOTE = "Sends the first minute or so of each track to your AI service, which listens and suggests a name.";
export const nameButtonText = (n: number) => `Name ${trackCount(n)} with AI`;
export const namingText = (number: number, at: number, of: number) => `Naming track ${number}… ${at} of ${of}`;
export const unheardText = (n: number) => (n ? `No name could be heard for ${trackCount(n)}.` : "");

interface Run {
  signal: AbortSignal;
  ask: (piece: PlanPiece, signal: AbortSignal) => Promise<{ title: string }>;
  /** Whether the person has named it meanwhile. */
  named: (key: string) => boolean;
  write: (piece: PlanPiece, title: string) => void;
  progress: (now: ToName, at: number, of: number) => void;
}

/** Names the pieces one after another until done, stopped or refused. */
export async function runNaming(list: readonly ToName[], { signal, ask, named, write, progress }: Run): Promise<{ unheard: number; problem: string }> {
  let unheard = 0;
  for (const [i, now] of list.entries()) {
    if (signal.aborted) break;
    if (named(now.key)) continue;
    progress(now, i + 1, list.length);
    try {
      const title = (await ask(now.piece, signal)).title.trim();
      if (signal.aborted) break;
      if (!title) unheard++;
      else if (!named(now.key)) write(now.piece, title);
    } catch (err) {
      return { unheard, problem: signal.aborted ? "" : (err as Error).message };
    }
  }
  return { unheard, problem: "" };
}
