import { useEffect, useRef, useState } from "react";
import { AiButton } from "../components/Ai";
import { IconLibrary, useIconLibrary } from "../components/IconPicker";
import { drawIcon, fetchCardIcons, type Picture } from "../lib/cardIcons";
import { NUMBER_ICON_MAX } from "../lib/cardsCreate";
import { hasMore } from "../lib/iconPicker";

/** A track's icon as the card shows it: a number on a dark tile (the bundled number icons). */
export function NumberIcon({ num, className = "" }: { num: number; className?: string }) {
  return (
    <span className={`cc-num${className ? ` ${className}` : ""}`} aria-hidden="true">
      {num}
    </span>
  );
}

/** The dark tile of a track: its picture when it has one, else its number. */
export function TrackTile({ num, picture }: { num: number; picture?: string }) {
  return <span className="cc-track-icon">{picture ? <img src={picture} alt="" width={32} height={32} loading="lazy" /> : <NumberIcon num={num} />}</span>;
}

type IconWay = "pictures" | "numbers";

interface Props {
  trackTitle: string;
  /** The track's place in the list: what it shows when nothing else is chosen. */
  position: number;
  iconNum: number | null;
  picture: Picture | null;
  /** "Pictures from track names" is on. */
  fromNames: boolean;
  onChoose: (choice: { iconNum: number | null; picture: Picture | null }) => void;
  onClose: () => void;
}

/** A dialog to pick a track's icon: a picture from the library, or one of the number icons (1 to 100). */
export function TrackIconPicker({ trackTitle, position, iconNum, picture, fromNames, onChoose, onClose }: Props) {
  const dialog = useRef<HTMLDialogElement>(null);
  // Numbers come first only for a chosen number: a new picture is made from the pictures part.
  const [way, setWay] = useState<IconWay>(iconNum === null ? "pictures" : "numbers");
  useEffect(() => dialog.current?.showModal(), []);
  const pick = (choice: { iconNum: number | null; picture: Picture | null }) => {
    onChoose(choice);
    dialog.current?.close();
  };
  const name = trackTitle || `track ${position}`;
  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog icon-picker"
      aria-labelledby="cc-icon-title"
      onClose={onClose}
      onClick={(e) => e.target === dialog.current && dialog.current?.close()}
    >
      <h2 id="cc-icon-title">Choose an icon for {name}</h2>
      <div className="adm-seg cc-seg" role="group" aria-label="Kind of icon">
        {(["pictures", "numbers"] as const).map((w) => (
          <button key={w} type="button" className={way === w ? "active" : ""} aria-pressed={way === w} onClick={() => setWay(w)}>
            {w === "pictures" ? "Pictures" : "Numbers"}
          </button>
        ))}
      </div>
      {way === "pictures" ? (
        <Pictures title={trackTitle.trim()} onPick={(p) => pick({ iconNum: null, picture: p })} />
      ) : (
        <div className="icon-grid cc-num-grid" role="group" aria-label="Number icons">
          {Array.from({ length: NUMBER_ICON_MAX }, (_, i) => i + 1).map((n) => (
            <button key={n} type="button" className="icon-cell" aria-label={`Number ${n}`} aria-pressed={iconNum === n} onClick={() => pick({ iconNum: n, picture: null })}>
              <NumberIcon num={n} />
            </button>
          ))}
        </div>
      )}
      <div className="info-actions">
        <button type="button" className="back-btn" disabled={iconNum === null && !picture} onClick={() => pick({ iconNum: null, picture: null })}>
          {fromNames ? "Use the picture from its name" : `Use its place in the list (${Math.min(position, NUMBER_ICON_MAX)})`}
        </button>
        <button type="button" className="back-btn" onClick={() => dialog.current?.close()}>Cancel</button>
      </div>
    </dialog>
  );
}

/** Draws from the track's name, so it needs one. */
export function MakeWithAi({ title, drawing, onDraw }: { title: string; drawing: boolean; onDraw: () => void }) {
  return <AiButton feature="pictures" disabled={drawing || !title} onClick={onDraw}>{drawing ? "Making…" : "Make one with AI"}</AiButton>;
}

/** The library part: search, the grid, more of it, and drawing a new one. */
function Pictures({ title, onPick }: { title: string; onPick: (picture: Picture) => void }) {
  const library = useIconLibrary(fetchCardIcons);
  const [drawing, setDrawing] = useState(false);
  const [problem, setProblem] = useState("");
  // A drawing that arrives after the person has moved on changes nothing.
  const here = useRef(true);
  useEffect(() => {
    here.current = true;
    return () => void (here.current = false);
  }, []);

  const draw = async () => {
    setDrawing(true);
    setProblem("");
    try {
      const made = await drawIcon(title);
      if (here.current) onPick(made);
    } catch (err) {
      if (here.current) {
        setProblem((err as Error).message);
        setDrawing(false);
      }
    }
  };

  return (
    <>
      <IconLibrary library={library} busy={drawing} onPick={onPick} />
      {problem && <p className="form-error" role="alert">{problem}</p>}
      <div className="info-actions">
        {hasMore(library.results) && (
          <button type="button" className="back-btn" disabled={library.loading || drawing} onClick={library.more}>Load more</button>
        )}
        <MakeWithAi title={title} drawing={drawing} onDraw={() => void draw()} />
      </div>
    </>
  );
}
