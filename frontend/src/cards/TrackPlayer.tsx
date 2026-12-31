import { useEffect, useImperativeHandle, useRef, useState, type Ref } from "react";
import { PauseIcon, PlayIcon } from "../components/Icons";
import { clockText, sectionAt, sectionCuts, type TimeMark } from "../lib/times";

export interface PlayerHandle {
  /** Plays from this many seconds in. */
  playFrom: (seconds: number) => void;
}

interface Props {
  src: string;
  duration: number;
  /** The tracks a split would make; with two or more the bar shows them and names the one playing. */
  sections?: readonly TimeMark[];
  ref?: Ref<PlayerHandle>;
}

/** Listen to an uploaded file: play or pause, seek, and the time. */
export function TrackPlayer({ src, duration, sections, ref }: Props) {
  const audio = useRef<HTMLAudioElement>(null);
  const [playing, setPlaying] = useState(false);
  const [at, setAt] = useState(0);
  const [problem, setProblem] = useState("");

  const play = () => {
    setProblem("");
    // A browser that cannot play the file rejects; the error event says so too.
    audio.current?.play()?.catch(() => setProblem("This file can't be played here."));
  };
  const seek = (seconds: number) => {
    if (audio.current) audio.current.currentTime = seconds;
    setAt(seconds);
  };
  useImperativeHandle(ref, () => ({ playFrom: (seconds) => (seek(seconds), play()) }));

  useEffect(() => {
    const element = audio.current;
    return () => element?.pause();
  }, []);

  const max = Math.max(1, Math.floor(duration));
  const index = sections && sections.length >= 2 ? sectionAt(sections, at) : -1;
  const title = index < 0 ? "" : sections![index].title || `Part ${index + 1}`;
  const bar = <input type="range" min={0} max={max} value={Math.floor(at)} aria-label="Place in the track" aria-valuetext={`${title ? `${title}, ` : ""}${clockText(at)} of ${clockText(duration)}`} onChange={(e) => seek(Number(e.target.value))} />;

  return (
    <div className="cc-player">
      <audio ref={audio} src={src} preload="none" onPlay={() => setPlaying(true)} onPause={() => setPlaying(false)} onTimeUpdate={(e) => setAt(e.currentTarget.currentTime)} onError={() => setProblem("This file can't be played here.")} />
      <button type="button" className="cc-play-btn" aria-label={playing ? "Pause" : "Play"} onClick={() => (playing ? audio.current?.pause() : play())}>
        {playing ? <PauseIcon /> : <PlayIcon />}
      </button>
      {index < 0 ? (
        bar
      ) : (
        <span className="cc-seek">
          <span className="cc-rail" aria-hidden="true">
            <span className="cc-rail-fill" style={{ width: `${Math.min(1, Math.floor(at) / max) * 100}%` }} />
            {sectionCuts(sections!, max).map((cut) => (
              <span key={cut} className="cc-tick" style={{ left: `${cut * 100}%` }} />
            ))}
          </span>
          {bar}
        </span>
      )}
      <span className="cc-track-time">
        {clockText(at)} / {clockText(duration)}
      </span>
      {title && <p className="cc-hint cc-section">{title}</p>}
      {problem && <p className="form-error" role="alert">{problem}</p>}
    </div>
  );
}
