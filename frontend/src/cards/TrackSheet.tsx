import { useMemo, useRef, useState } from "react";
import { shownIconNum, trackCount, type DraftReply, type EditTrack } from "../lib/cardsCreate";
import { iconHint, type Picture } from "../lib/cardIcons";
import { willSplit } from "../lib/cardSplit";
import { audioUrl, saveMarks } from "./draftApi";
import { TrackIconPicker, TrackTile } from "./TrackIconPicker";
import { RowBody } from "./rows";
import { Sheet } from "./Sheet";
import { firstWay, SplitView, type Way } from "./SplitView";
import { TrackPlayer, type PlayerHandle } from "./TrackPlayer";
import type { TimeMark } from "../lib/times";
import { usePlan } from "./usePlan";

interface Props {
  draftId: string;
  track: EditTrack;
  /** A whole file's place among the card's tracks, from 0, and how many there are. */
  index: number;
  count: number;
  splitChapters: boolean;
  /** How many tracks this file becomes, from the plan. */
  pieces: number;
  /** "Pictures from track names" is on, and what was found for this track. */
  fromNames?: boolean;
  matched?: Picture;
  onEdit: (change: Partial<EditTrack>) => void;
  onMove: (to: number) => void;
  onRemove: () => void;
  /** The server's list after marks were saved. */
  onReply: (reply: DraftReply) => void;
  onClose: () => void;
}

/** One track: its title, icon, a listen, its place, splitting it and taking it off the card. */
export function TrackSheet({ draftId, track, index, count, splitChapters, pieces, fromNames = false, matched, onEdit, onMove, onRemove, onReply, onClose }: Props) {
  const [splitting, setSplitting] = useState(false);
  const [way, setWay] = useState<Way>(() => firstWay(track));
  const [choice, setChoice] = useState<{ marks: TimeMark[] | null; count: number; list: TimeMark[] } | null>(null);
  const [picking, setPicking] = useState(false);
  const [saving, setSaving] = useState(false);
  const [problem, setProblem] = useState("");
  const player = useRef<PlayerHandle>(null);

  const name = track.title.trim() || track.guess;
  const split = willSplit(track, splitChapters);
  const picture = track.picture ?? matched;
  // The exact cut of the file's chapters, long ones in parts. Marks would stand in the way of it.
  const chapterPlan = usePlan(draftId, splitting && way === "chapters" && !track.splitMarks ? { tracks: [{ id: track.id, title: track.title.trim(), split: true }], splitChapters: true } : null).plan;
  const chapterPieces = useMemo(() => chapterPlan?.tracks.map((p) => ({ title: p.title, start: p.start })) ?? null, [chapterPlan]);

  const save = async (marks: TimeMark[] | null, splits: boolean) => {
    setSaving(true);
    setProblem("");
    try {
      // No marks of its own: put the file's chapters back, if marks had replaced them.
      if (marks || track.splitMarks) onReply(await saveMarks(draftId, track.id, marks ?? []));
      onEdit({ split: splits });
      setSplitting(false);
    } catch (err) {
      setProblem((err as Error).message);
    }
    setSaving(false);
  };

  const listen = <TrackPlayer ref={player} src={audioUrl(draftId, track.id)} duration={track.duration} sections={splitting ? choice?.list : undefined} />;

  return (
    <>
      <Sheet
        title={splitting ? `Split ${name}` : name}
        onClose={onClose}
        onBack={splitting ? () => setSplitting(false) : undefined}
        footer={
          splitting && (
            <>
              {problem && <p className="form-error" role="alert">{problem}</p>}
              {split && (
                <button type="button" className="back-btn" disabled={saving} onClick={() => void save(null, false)}>Don't split</button>
              )}
              <button type="button" className="primary-btn" disabled={!choice || saving} onClick={() => choice && void save(choice.marks, true)}>
                {saving ? "Saving…" : choice ? `Use these ${trackCount(choice.count)}` : "Use these tracks"}
              </button>
            </>
          )
        }
      >
        {/* The same player on both pages, so that splitting does not stop it. */}
        {!splitting && (
          <label className="cc-field">
            <span className="cc-label">Title</span>
            <input type="text" className="adm-input" maxLength={200} placeholder={track.guess} value={track.title} onChange={(e) => onEdit({ title: e.target.value })} />
          </label>
        )}
        {/* A file that becomes several tracks has no icon of its own. */}
        {!splitting && !(split && pieces > 1) && (
          <button type="button" className="cc-box cc-row" onClick={() => setPicking(true)}>
            <TrackTile num={shownIconNum(track, index + 1)} picture={picture?.url} />
            <span className="cc-row-text">
              <span className="cc-row-title">Icon</span>
              <span className="cc-hint">{iconHint(track, !!matched)}</span>
            </span>
          </button>
        )}
        {listen}
        {splitting ? (
          <SplitView draftId={draftId} track={track} chapterPieces={chapterPieces} way={way} onWay={setWay} onChoice={setChoice} onPlay={(s) => player.current?.playFrom(s)} />
        ) : (
          <>
            {/* A split file's tracks each have their own place, set in the list. */}
            {!(split && pieces > 1) && (
              <div className="cc-move">
                <button type="button" className="back-btn" disabled={index === 0} onClick={() => onMove(index - 1)}>Move up</button>
                <button type="button" className="back-btn" disabled={index === count - 1} onClick={() => onMove(index + 1)}>Move down</button>
                <span className="cc-hint" role="status">Track {index + 1} of {count}</span>
              </div>
            )}
            <button type="button" className="cc-box cc-row" onClick={() => (setChoice(null), setWay(firstWay(track)), setSplitting(true))}>
              <RowBody icon="details" title="Split this track" hint={split && pieces > 1 ? trackCount(pieces) : "Not split"} />
            </button>
            <button type="button" className="danger-btn cc-remove" onClick={onRemove}>Remove from card</button>
          </>
        )}
      </Sheet>
      {picking && (
        <TrackIconPicker trackTitle={name} position={index + 1} iconNum={track.iconNum} picture={track.picture ?? null} fromNames={fromNames} onChoose={onEdit} onClose={() => setPicking(false)} />
      )}
    </>
  );
}
