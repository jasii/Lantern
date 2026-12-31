import { useEffect, useMemo, useState } from "react";
import { hasFileChapters, trackCount, type EditTrack } from "../lib/cardsCreate";
import { clockText, parseTimes, pieces, timesText, type TimeMark } from "../lib/times";
import { readPauses, startPauses, type Pauses, type Strength } from "./draftApi";

export type Way = "chapters" | "pauses" | "times";

const WAYS: { value: Way; label: string }[] = [
  { value: "chapters", label: "Chapters" },
  { value: "pauses", label: "Pauses" },
  { value: "times", label: "Times" },
];
const STRENGTHS: { value: Strength; label: string }[] = [
  { value: "low", label: "Fewer" },
  { value: "medium", label: "Normal" },
  { value: "high", label: "More pieces" },
];
const MARKS_MAX = 500;

/** The ways that apply to a track: "Chapters" only when the file has its own. */
export const waysFor = (track: Pick<EditTrack, "fileChapters">) => WAYS.filter((w) => w.value !== "chapters" || hasFileChapters(track));

export const firstWay = (track: Pick<EditTrack, "fileChapters" | "splitMarks">): Way => (track.splitMarks ? "times" : hasFileChapters(track) ? "chapters" : "pauses");

/** Follows the search for pauses in one file, starting it the first time it is wanted. */
function usePauses(draftId: string, trackId: string, wanted: boolean) {
  const [found, setFound] = useState<Pauses | null>(null);
  const [problem, setProblem] = useState("");
  const [again, setAgain] = useState(0);
  const settled = found?.state === "done" || found?.state === "error";

  useEffect(() => {
    if (!wanted || settled) return;
    let stale = false;
    let timer = 0;
    const take = (next: Pauses) => {
      if (stale) return;
      setFound(next);
      setProblem("");
      if (next.state !== "done" && next.state !== "error") timer = window.setTimeout(() => readPauses(draftId, trackId).then(take, fail), 1000);
    };
    const fail = (err: Error) => !stale && setProblem(err.message);
    startPauses(draftId, trackId).then(take, fail);
    return () => {
      stale = true;
      clearTimeout(timer);
    };
  }, [draftId, trackId, wanted, settled, again]);

  const retry = () => {
    setFound(null);
    setProblem("");
    setAgain((n) => n + 1);
  };
  return { found, problem: problem || (found?.state === "error" ? found.message || "The pauses could not be found." : ""), retry };
}

/** The list a split would make: name and start time; tapping one plays from there. */
export function PieceList({ list, onPlay }: { list: readonly TimeMark[]; onPlay: (seconds: number) => void }) {
  if (!list.length) return null;
  return (
    <ol className="cc-box cc-pieces">
      {list.map((p, i) => (
        <li key={i}>
          <button type="button" className="cc-row" onClick={() => onPlay(p.start)} aria-label={`Play ${p.title} from ${clockText(p.start)}`}>
            <span className="cc-row-text">
              <span className="cc-row-title">{p.title}</span>
            </span>
            <span className="cc-track-time">{clockText(p.start)}</span>
          </button>
        </li>
      ))}
    </ol>
  );
}

interface Props {
  draftId: string;
  track: EditTrack;
  /** The file's chapters as the make job would cut them (long ones in parts), when known. */
  chapterPieces: readonly TimeMark[] | null;
  way: Way;
  onWay: (way: Way) => void;
  /** What "Use these tracks" would save: null when this way has nothing usable. */
  onChoice: (choice: { marks: TimeMark[] | null; count: number; list: TimeMark[] } | null) => void;
  onPlay: (seconds: number) => void;
}

/** Split one track by its chapters, its pauses or typed times. */
export function SplitView({ draftId, track, chapterPieces, way, onWay, onChoice, onPlay }: Props) {
  const ways = waysFor(track);
  const [strength, setStrength] = useState<Strength>("medium");
  const [text, setText] = useState(() => (track.splitMarks ? timesText(track.chapters) : ""));
  const { found, problem, retry } = usePauses(draftId, track.id, way === "pauses");
  const options = found?.state === "done" ? found.options?.[strength] : undefined;
  const typed = useMemo(() => parseTimes(text, track.duration), [text, track.duration]);

  const list = useMemo<TimeMark[]>(() => {
    if (way === "chapters") return [...(chapterPieces ?? track.fileChapters)];
    if (way === "pauses") return options?.map((m) => ({ title: m.title, start: m.start })) ?? [];
    return pieces(typed.marks);
  }, [way, chapterPieces, track.fileChapters, options, typed]);

  const usable = list.length >= 2 && (way === "chapters" || list.length <= MARKS_MAX);
  useEffect(() => {
    // Typed times are sent as typed; the server adds the "Intro" and the part names itself.
    onChoice(usable ? { marks: way === "chapters" ? null : way === "pauses" ? list : typed.marks.length >= 2 ? typed.marks : list, count: list.length, list } : null);
  }, [usable, way, list, typed, onChoice]);

  return (
    <>
      <div className="adm-seg cc-seg" role="group" aria-label="How to split">
        {ways.map((w) => (
          <button key={w.value} type="button" aria-pressed={way === w.value} className={way === w.value ? "active" : ""} onClick={() => onWay(w.value)}>
            {w.label}
          </button>
        ))}
      </div>

      {way === "chapters" && <p className="cc-hint">{track.fileChapters.length} chapters in this file.</p>}

      {way === "pauses" && (
        <>
          <div className="adm-seg cc-seg" role="group" aria-label="How many pieces">
            {STRENGTHS.map((s) => (
              <button key={s.value} type="button" aria-pressed={strength === s.value} className={strength === s.value ? "active" : ""} onClick={() => setStrength(s.value)}>
                {s.label}
              </button>
            ))}
          </div>
          {problem ? (
            <div className="cc-problem">
              <p className="form-error" role="alert">{problem}</p>
              <button type="button" className="back-btn" onClick={retry}>Try again</button>
            </div>
          ) : (
            <p className="cc-hint" role="status">
              {found?.state !== "done" ? "Listening for pauses…" : list.length ? `${trackCount(list.length)} found.` : "No pauses to split at. Try More pieces, or Times."}
            </p>
          )}
        </>
      )}

      {way === "times" && (
        <>
          <label className="cc-field">
            <span className="cc-label">Times, one per line</span>
            <textarea className="adm-input cc-times" rows={6} placeholder={"0:00 Intro\n1:02:33 Chapter two"} value={text} onChange={(e) => setText(e.target.value)} />
          </label>
          <p className="cc-hint" role="status">
            {typed.marks.length} {typed.marks.length === 1 ? "time" : "times"} found.{list.length > MARKS_MAX ? ` At most ${MARKS_MAX} tracks.` : ""}
          </p>
          {typed.odd.length > 0 && (
            <ul className="cc-odd" aria-label="Lines left out">
              {typed.odd.map((o) => (
                <li key={o.line}>
                  Line {o.line}, {o.why}: {o.text}
                </li>
              ))}
            </ul>
          )}
        </>
      )}

      <PieceList list={list} onPlay={onPlay} />
    </>
  );
}
