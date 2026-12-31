/** Pure helpers for the order of a card's final tracks: arranging, runs of one file, rows and moves. */

import { pieceKey, type EditTrack, type TrackRef } from "./cardsCreate";
import type { FilePlace } from "./cardPieces";
import type { PlanPiece } from "./cardSplit";

/** One final track: a whole file, or one piece of a split file. */
export interface Output extends TrackRef {
  /** Goes by file and cut, never by position. */
  key: string;
  whole: boolean;
  /** Null for a whole file. */
  piece: PlanPiece | null;
}

/** The tracks as the files are listed, each file's pieces by time. */
export const outputsOf = (tracks: readonly EditTrack[], at: readonly FilePlace[]): Output[] =>
  tracks.flatMap((t, i): Output[] => {
    const pieces = at[i].pieces;
    if (!pieces) return [{ key: t.id, trackId: t.id, start: 0, end: t.duration, whole: true, piece: null }];
    return pieces.map((p) => ({ key: `${t.id}:${pieceKey(p)}`, trackId: t.id, start: p.start, end: p.end, whole: false, piece: p }));
  });

/** How far a cut may be off and still be the same one. */
const NEAR = 0.05;

/** The same as the server does: the tracks `order` names, in its order, then each other one after its neighbour. */
export function arrange<T extends TrackRef & { whole: boolean }>(list: readonly T[], order: readonly TrackRef[] | null): T[] {
  if (!order?.length) return [...list];
  const used = new Set<T>();
  const out: T[] = [];
  for (const e of order) {
    const found = list.find((t) => !used.has(t) && t.trackId === e.trackId && (t.whole || (Math.abs(t.start - e.start) <= NEAR && Math.abs(t.end - e.end) <= NEAR)));
    if (!found) continue;
    used.add(found);
    out.push(found);
  }
  list.forEach((t, i) => {
    if (!used.has(t)) out.splice(i ? out.indexOf(list[i - 1]) + 1 : 0, 0, t);
  });
  return out;
}

/** The files in the order their first tracks are shown. */
export const filesInOrder = (tracks: readonly EditTrack[], order: readonly TrackRef[]): EditTrack[] =>
  arrange(tracks.map((t) => ({ trackId: t.id, start: 0, end: t.duration, whole: true, t })), order).map((w) => w.t);

/** Neighbouring tracks of one split file together; a whole file alone. */
export function runsOf(list: readonly Output[]): Output[][] {
  const runs: Output[][] = [];
  for (const o of list) {
    const last = runs[runs.length - 1];
    if (last && !o.whole && !last[0].whole && last[0].trackId === o.trackId) last.push(o);
    else runs.push([o]);
  }
  return runs;
}

export type Row =
  | { type: "file"; key: string; out: Output; number: number }
  | { type: "header"; key: string; trackId: string; items: Output[]; number: number; of: number; open: boolean }
  /** Where a file's naming from the audio goes: under its first header, else under its first piece. */
  | { type: "naming"; key: string; trackId: string; open: boolean }
  | { type: "piece"; key: string; out: Output; number: number; inRun: boolean };

/** The list from top to bottom. The pieces under a closed header are left out. */
export function rowsOf(list: readonly Output[], isOpen: (trackId: string, pieces: number) => boolean): Row[] {
  const total = new Map<string, number>();
  for (const o of list) total.set(o.trackId, (total.get(o.trackId) ?? 0) + 1);
  const runs = runsOf(list);
  const headed = new Set(runs.filter((r) => r.length > 1).map((r) => r[0].trackId));
  const named = new Set<string>();
  const rows: Row[] = [];
  let number = 1;
  for (const run of runs) {
    const { trackId, whole } = run[0];
    const of = total.get(trackId)!;
    const open = isOpen(trackId, of);
    const inRun = run.length > 1;
    const naming = (shown: boolean) => {
      named.add(trackId);
      rows.push({ type: "naming", key: `n:${trackId}`, trackId, open: shown });
    };
    if (whole) rows.push({ type: "file", key: run[0].key, out: run[0], number });
    else {
      if (inRun) {
        rows.push({ type: "header", key: `h:${run[0].key}`, trackId, items: run, number, of, open });
        if (!named.has(trackId)) naming(open);
      }
      if (!inRun || open) run.forEach((out, i) => rows.push({ type: "piece", key: out.key, out, number: number + i, inRun }));
      if (!headed.has(trackId) && !named.has(trackId)) naming(true);
    }
    number += run.length;
  }
  return rows;
}

/** What is moved: one row, or a header's whole run. */
export type MoveKind = "track" | "run";

/** What a move passes as one. A run move passes every run whole; a track move only the closed ones. */
export const unitsOf = (list: readonly Output[], kind: MoveKind, isOpen: (trackId: string, pieces: number) => boolean): string[][] => {
  const total = new Map<string, number>();
  for (const o of list) total.set(o.trackId, (total.get(o.trackId) ?? 0) + 1);
  return runsOf(list).flatMap((run) => {
    const keys = run.map((o) => o.key);
    return kind === "run" || !isOpen(run[0].trackId, total.get(run[0].trackId)!) ? [keys] : keys.map((k) => [k]);
  });
};

/** The keys with the unit holding `key` put before or after the one holding `target`; null when nothing moves. */
export function moveTo(units: readonly string[][], key: string, target: string, after: boolean): string[] | null {
  const moved = units.find((u) => u.includes(key));
  if (!moved || moved.includes(target)) return null;
  const rest = units.filter((u) => u !== moved);
  const at = rest.findIndex((u) => u.includes(target));
  if (at < 0) return null;
  rest.splice(after ? at + 1 : at, 0, moved);
  const next = rest.flat();
  return next.join("\n") === units.flat().join("\n") ? null : next;
}

/** One place up (-1) or down (1); null at the end of the list. */
export function step(units: readonly string[][], key: string, by: -1 | 1): string[] | null {
  const at = units.findIndex((u) => u.includes(key));
  const other = at < 0 ? undefined : units[at + by];
  return other ? moveTo(units, key, other[0], by > 0) : null;
}

export const refsOf = (list: readonly Output[], keys: readonly string[]): TrackRef[] => {
  const by = new Map(list.map((o) => [o.key, o]));
  return keys.flatMap((k) => {
    const o = by.get(k);
    return o ? [{ trackId: o.trackId, start: o.start, end: o.end }] : [];
  });
};

/** Where the moved tracks are now, for the screen reader. */
export function placeText(keys: readonly string[], moved: readonly string[]): string {
  const first = keys.indexOf(moved[0]) + 1;
  return moved.length > 1 ? `Tracks ${first} to ${first + moved.length - 1} of ${keys.length}` : `Track ${first} of ${keys.length}`;
}
