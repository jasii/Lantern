import type { PointerEvent } from "react";
import type { MoveKind } from "../lib/cardOrder";

/** The same object for the life of the list, so that rows that did not change are not drawn again. */
export interface Moves {
  start: (e: PointerEvent<HTMLElement>, row: string, key: string, kind: MoveKind) => void;
  step: (key: string, kind: MoveKind, by: -1 | 1) => void;
}

/** Drags a row, or moves it with the arrow keys. The two hidden buttons are for screen readers, which keep the arrows. */
export function RowHandle({ row, unit, kind = "track", what, moves }: { row: string; unit: string; kind?: MoveKind; what: string; moves: Moves }) {
  return (
    <span className="cc-move-by">
      <button
        type="button"
        className="cc-handle"
        aria-label={`Move ${what}`}
        title="Drag, or use the up and down arrow keys"
        onPointerDown={(e) => moves.start(e, row, unit, kind)}
        onKeyDown={(e) => {
          if (e.key !== "ArrowUp" && e.key !== "ArrowDown") return;
          e.preventDefault();
          moves.step(unit, kind, e.key === "ArrowUp" ? -1 : 1);
        }}
      >
        <span aria-hidden="true">⋮⋮</span>
      </button>
      <button type="button" className="sr-only" tabIndex={-1} onClick={() => moves.step(unit, kind, -1)}>Move {what} up</button>
      <button type="button" className="sr-only" tabIndex={-1} onClick={() => moves.step(unit, kind, 1)}>Move {what} down</button>
    </span>
  );
}
