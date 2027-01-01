import { memo, useCallback, useId, useLayoutEffect, useRef, useState } from "react";
import { expandedByDefault, pieceIcon, pieceName, places, showLabel } from "../lib/cardPieces";
import { arrange, moveTo, outputsOf, placeText, rowsOf, step, unitsOf, type MoveKind, type Row } from "../lib/cardOrder";
import { pieceKey, shownIconNum, trackCount, type EditTrack, type TrackRef } from "../lib/cardsCreate";
import { trackTimeLabel, type PlanPiece } from "../lib/cardSplit";
import { RowHandle, type Moves } from "./RowHandle";
import { FileNaming, PieceRow, type SetPieceName } from "./SplitTracks";
import { TrackTile } from "./TrackIconPicker";
import { useRowDrag } from "./useRowDrag";

interface Props {
  draftId?: string;
  tracks: EditTrack[];
  splitChapters: boolean;
  /** The tracks each file becomes, from the plan. */
  planned: ReadonlyMap<string, PlanPiece[]>;
  /** The order the person gave the card's tracks; null follows the files. */
  order?: readonly TrackRef[] | null;
  /** Pictures found from the track names. */
  matched?: ReadonlyMap<string, { url: string }>;
  fromNames?: boolean;
  active?: boolean;
  /** Split files the person has opened or closed; the rest follow their length. */
  opened?: Readonly<Record<string, boolean>>;
  onToggle?: (id: string, open: boolean) => void;
  onPieceName?: SetPieceName;
  onPickPiece?: (trackId: string, key: string) => void;
  onOpen: (id: string) => void;
  /** The keys of all the card's tracks in their new order. */
  onArrange: (keys: string[]) => void;
}

const none = () => {};
const closed: Readonly<Record<string, boolean>> = {};

/** The card's tracks in one box of compact rows. Tapping a file opens its page; a handle drags its row. */
export function TrackList({ draftId = "", tracks, splitChapters, planned, order = null, matched, fromNames = false, active = true, opened = closed, onToggle = none, onPieceName = none, onPickPiece = none, onOpen, onArrange }: Props) {
  const prefix = useId();
  const list = arrange(outputsOf(tracks, places(tracks, splitChapters, planned)), order);
  const isOpen = (trackId: string, pieces: number) => expandedByDefault(opened[trackId], pieces);
  const rows = rowsOf(list, isOpen);
  const [said, setSaid] = useState("");
  // What was moved by key, whose handle keeps the focus.
  const refocus = useRef<{ key: string; kind: MoveKind } | null>(null);

  const apply = (next: string[] | null, moved: string[]) => {
    if (!next) return false;
    onArrange(next);
    setSaid(placeText(next, moved));
    return true;
  };
  const move = (key: string, kind: MoveKind, to: (units: string[][]) => string[] | null) => {
    const units = unitsOf(list, kind, isOpen);
    return apply(to(units), units.find((u) => u.includes(key)) ?? [key]);
  };
  const { list: box, dragging, start } = useRowDrag((key, kind, over) => move(key, kind, (units) => moveTo(units, key, over.key, over.after)));

  // The same functions on every render, so that typing a title does not redraw 300 rows.
  const latest = useRef({ move, onOpen, onName: onPieceName, onPick: onPickPiece });
  latest.current = { move, onOpen, onName: onPieceName, onPick: onPickPiece };
  const moves = useRef<Moves>({
    start,
    step: (key, kind, by) => {
      // Only a move that happens: the list is drawn again then.
      if (latest.current.move(key, kind, (units) => step(units, key, by))) refocus.current = { key, kind };
    },
  }).current;
  const open = useCallback((id: string) => latest.current.onOpen(id), []);
  const rename = useCallback<SetPieceName>((...a) => latest.current.onName(...a), []);
  const pick = useCallback((trackId: string, key: string) => latest.current.onPick(trackId, key), []);

  useLayoutEffect(() => {
    const moved = refocus.current;
    if (!moved) return;
    refocus.current = null;
    const own = rows.find((r) => moved.kind === "track" && r.type !== "naming" && r.key === moved.key);
    const row = own ?? rows.find((r) => r.type === "header" && r.items.some((o) => o.key === moved.key));
    const el = [...(box.current?.children ?? [])].find((c) => (c as HTMLElement).dataset.row === row?.key);
    el?.querySelector<HTMLElement>(".cc-handle")?.focus();
  });

  const mark = (key: string) => {
    const over = dragging?.over;
    if (dragging?.row === key) return " is-dragged";
    return over ? (over.key === key ? (over.after ? " drop-after" : " drop-before") : "") : "";
  };
  const byId = new Map(tracks.map((t) => [t.id, t]));

  const draw = (r: Row) => {
    if (r.type === "naming") {
      const t = byId.get(r.trackId)!;
      const own = list.flatMap((o, i) => (o.trackId === t.id && o.piece ? [{ piece: o.piece, number: i + 1 }] : []));
      return <FileNaming key={r.key} draftId={draftId} track={t} pieces={own} open={r.open} active={active} away={!!dragging} onName={rename} />;
    }
    if (r.type === "header") {
      const t = byId.get(r.trackId)!;
      const count = r.items.length;
      // A drag shows open runs as plain rows, so their headers leave. A header drag shows every run closed.
      const hidden = dragging?.kind === "track" && r.open && dragging.row !== r.key;
      return (
        <SplitRow
          key={r.key}
          row={r.key}
          unit={r.items[0].key}
          id={t.id}
          title={t.title.trim() || t.guess}
          line={count === r.of ? trackCount(count) : `${count} of its ${trackCount(r.of)}`}
          count={count}
          expanded={r.open && dragging?.kind !== "run"}
          controls={r.open ? r.items.map((o) => prefix + o.key).join(" ") : undefined}
          mark={hidden ? "" : mark(dragging?.row === r.key ? r.key : r.items[0].key)}
          hidden={hidden}
          moves={moves}
          onOpen={open}
          onToggle={onToggle}
        />
      );
    }
    const t = byId.get(r.out.trackId)!;
    const p = r.out.piece;
    if (!p) {
      return (
        <TrackRow
          key={r.key}
          row={r.key}
          id={t.id}
          title={t.title.trim() || t.guess}
          time={trackTimeLabel(t, splitChapters, planned.get(t.id)?.length)}
          number={r.number}
          icon={shownIconNum(t, r.number)}
          picture={t.picture?.url ?? matched?.get(t.id)?.url}
          mark={mark(r.key)}
          moves={moves}
          onOpen={open}
        />
      );
    }
    const edit = t.pieces?.[pieceKey(p)];
    const icon = pieceIcon(p, edit, r.number, fromNames);
    return (
      <PieceRow
        key={r.key}
        id={prefix + r.key}
        rowKey={r.key}
        trackId={t.id}
        piece={p}
        start={p.start}
        end={p.end}
        guess={p.guess}
        number={r.number}
        own={edit?.title}
        name={pieceName(p, edit)}
        picture={icon.picture}
        tile={icon.num}
        from={r.type === "piece" && r.inRun ? undefined : t.title.trim() || t.guess}
        mark={mark(r.key)}
        hidden={dragging?.kind === "run" && r.type === "piece" && r.inRun}
        moves={moves}
        onName={rename}
        onPick={pick}
      />
    );
  };

  return (
    <>
      <ol ref={box} className="cc-box cc-track-list">
        {rows.map(draw)}
      </ol>
      <p className="sr-only" role="status">{said}</p>
    </>
  );
}

interface RowProps {
  row: string;
  id: string;
  title: string;
  mark: string;
  moves: Moves;
  onOpen: (id: string) => void;
}

const TrackRow = memo(function TrackRow({ row, id, title, number, icon, picture, time, mark, moves, onOpen }: RowProps & { number: number; icon: number; picture?: string; time: string }) {
  return (
    <li className={`cc-track cc-row-split${mark}`} data-row={row} data-key={row}>
      <button type="button" className="cc-row" onClick={() => onOpen(id)}>
        <TrackTile num={icon} picture={picture} />
        <span className="cc-row-text">
          <span className="sr-only">Track {number}: </span>
          <span className="cc-row-title">{title}</span>
        </span>
        <span className="cc-track-time">{time}</span>
      </button>
      <RowHandle row={row} unit={row} what={`track ${number}, ${title}`} moves={moves} />
    </li>
  );
});

interface SplitRowProps extends RowProps {
  /** The key of its first track. */
  unit: string;
  line: string;
  count: number;
  expanded: boolean;
  controls?: string;
  hidden: boolean;
  onToggle: (id: string, open: boolean) => void;
}

/** A run of a split file's tracks. It isn't a track itself, so it has no number or icon. */
function SplitRow({ row, unit, id, title, line, mark, moves, onOpen, count, expanded, controls, hidden, onToggle }: SplitRowProps) {
  const label = showLabel(expanded, count);
  return (
    <li className={`cc-track cc-split-track${mark}`} data-row={row} data-key={unit} hidden={hidden}>
      <div className="cc-row-split">
        <button type="button" className="cc-row" onClick={() => onOpen(id)}>
          <span className="cc-track-icon is-cut" aria-hidden="true">
            <svg viewBox="0 0 24 24" width={22} height={22} fill="none" stroke="currentColor" strokeWidth={2} strokeLinecap="round">
              <circle cx="6" cy="6" r="3" />
              <circle cx="6" cy="18" r="3" />
              <path d="M8.5 7.8L20 18M8.5 16.2L20 6" />
            </svg>
          </span>
          <span className="cc-row-text">
            <span className="cc-row-title">{title}</span>
            {/* Under the title: beside it there is no room left on a narrow screen. */}
            <span className="cc-hint">{line}</span>
          </span>
        </button>
        <button type="button" className="cc-mini-btn cc-expand" aria-expanded={expanded} aria-controls={controls} aria-label={label} title={label} onClick={() => onToggle(id, !expanded)}>
          <svg viewBox="0 0 24 24" width={20} height={20} fill="none" stroke="currentColor" strokeWidth={2.5} strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M9 6l6 6-6 6" />
          </svg>
        </button>
        <RowHandle row={row} unit={unit} kind="run" what={`the ${trackCount(count)} from ${title}`} moves={moves} />
      </div>
    </li>
  );
}
