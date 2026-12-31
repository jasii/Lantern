import { memo, useCallback, useEffect, useRef, useState } from "react";
import { AiButton, useAi } from "../components/Ai";
import { IconTitleRow } from "../components/TrackIcons";
import { editPiece, nameButtonText, NAMING_NOTE, namingText, runNaming, toName, unheardText } from "../lib/cardPieces";
import { pieceKey, type EditTrack } from "../lib/cardsCreate";
import type { PlanPiece } from "../lib/cardSplit";
import { clockText } from "../lib/times";
import { nameTrack } from "./draftApi";
import { RowHandle, type Moves } from "./RowHandle";

export type SetPieceName = (trackId: string, piece: PlanPiece, title: string) => void;

interface NamingProps {
  draftId: string;
  track: EditTrack;
  /** The file's pieces with their numbers, in the order they are shown. */
  pieces: readonly { piece: PlanPiece; number: number }[];
  open: boolean;
  /** Whether the page is the one on screen. */
  active: boolean;
  /** A row is being dragged: only plain rows of tracks show. */
  away: boolean;
  onName: SetPieceName;
}

/** Naming a split file's tracks from the audio. It stays in the list while hidden, so that a run goes on. */
export function FileNaming({ draftId, track, pieces, open, active, away, onName }: NamingProps) {
  const run = useRef<AbortController | null>(null);
  const [progress, setProgress] = useState<{ key: string; at: number; of: number } | null>(null);
  const [said, setSaid] = useState({ unheard: "", problem: "" });
  const edits = useRef(track.pieces);
  edits.current = track.pieces;
  const wanted = toName(pieces, track.pieces);

  const stop = useCallback(() => {
    run.current?.abort();
    run.current = null;
    setProgress(null);
  }, []);

  // Another split, leaving, or closing the page ends the run; moving tracks does not.
  const cuts = `${track.split}|${track.chapters.map((c) => c.start).join()}|${pieces.map((p) => pieceKey(p.piece)).sort().join()}`;
  useEffect(() => {
    setSaid({ unheard: "", problem: "" });
    return stop;
  }, [cuts, stop]);
  useEffect(() => {
    if (!active) stop();
  }, [active, stop]);

  const start = async () => {
    const controller = new AbortController();
    run.current = controller;
    setSaid({ unheard: "", problem: "" });
    const done = await runNaming(wanted, {
      signal: controller.signal,
      ask: (piece, signal) => nameTrack(draftId, track.id, piece, signal),
      named: (key) => !!edits.current?.[key]?.title?.trim(),
      write: (piece, title) => {
        // The next question may come before the page has drawn this answer.
        edits.current = editPiece(edits.current, piece, { title });
        onName(track.id, piece, title);
      },
      progress: (now, at, of) => setProgress({ key: now.key, at, of }),
    });
    if (controller.signal.aborted) return;
    run.current = null;
    setProgress(null);
    setSaid({ unheard: unheardText(done.unheard), problem: done.problem });
  };

  const running = !!progress;
  const ai = useAi("naming");
  const shown = ai.state !== "none" && !away && (running || (open && (wanted.length > 0 || !!said.unheard || !!said.problem)));
  return (
    <li className="cc-naming" hidden={!shown}>
      {ai.state !== "none" && (
        <>
          {(running || wanted.length > 0) && (
            // One button for both, so that focus stays on it.
            <AiButton feature="naming" onClick={running ? stop : () => void start()}>{running ? "Stop" : nameButtonText(wanted.length)}</AiButton>
          )}
          {!running && wanted.length > 0 && <p className="cc-hint">{ai.problem || NAMING_NOTE}</p>}
          <p className="cc-hint" role="status">
            {progress ? namingText(pieces.find((p) => pieceKey(p.piece) === progress.key)?.number ?? 0, progress.at, progress.of) : said.unheard}
          </p>
          {said.problem && <p className="form-error" role="alert">{said.problem}</p>}
        </>
      )}
    </li>
  );
}

interface RowProps {
  id: string;
  /** Its key among the card's tracks. */
  rowKey: string;
  trackId: string;
  piece: PlanPiece;
  start: number;
  end: number;
  guess: string;
  number: number;
  /** The person's own name for it, if any. */
  own?: string;
  name: string;
  picture?: string;
  tile: number;
  /** The file's title, for a piece that has no header above it. */
  from?: string;
  mark: string;
  hidden: boolean;
  moves: Moves;
  onName: SetPieceName;
  onPick: (trackId: string, key: string) => void;
}

/** Compared without `piece`, which is new on every plan reply even when nothing in the row changed. */
const sameRow = (a: RowProps, b: RowProps) => (Object.keys(a) as (keyof RowProps)[]).every((k) => k === "piece" || a[k] === b[k]);

/** One track of a split file. */
export const PieceRow = memo(function PieceRow({ id, rowKey, trackId, piece, start, end, guess, number, own, name, picture, tile, from, mark, hidden, moves, onName, onPick }: RowProps) {
  // While the box is being typed in it shows just that, even empty; the guess comes back when focus leaves.
  const [typing, setTyping] = useState<string | null>(null);
  return (
    <IconTitleRow
      item={{ id, className: `cc-track cc-piece-row${mark}`, hidden, "data-row": rowKey, "data-key": rowKey }}
      end={<RowHandle row={rowKey} unit={rowKey} what={`track ${number}, ${name}`} moves={moves} />}
      num={number}
      label={`Title of track ${number}`}
      value={typing ?? own ?? guess}
      placeholder={guess}
      buttonLabel={`Change the icon for track ${number}, ${name}`}
      picture={picture}
      tile={tile}
      onValue={(next) => {
        setTyping(next);
        onName(trackId, piece, next);
      }}
      onBlur={() => setTyping(null)}
      onPickIcon={() => onPick(trackId, pieceKey(piece))}
    >
      <span className="cc-piece-time">{from ? `${clockText(end - start)}, ${from}` : clockText(end - start)}</span>
    </IconTitleRow>
  );
}, sameRow);
