import { NextIcon, PauseIcon, PlayIcon, PrevIcon } from "../components/Icons";
import { Spinner } from "../components/Spinner";
import { RepeatButton } from "./RepeatButton";
import { showRepeatButton } from "./repeat";
import { PlaybackError } from "./PlaybackError";
import { useLayout } from "./layoutContext";
import { usePlayer } from "./PlayerContext";
import { Scrubber } from "./Scrubber";
import { SleepMenu } from "./SleepMenu";
import { SpeedMenu } from "./SpeedMenu";

export function Controls() {
  const { playing, status, volume, repeat, toggle, previous, next, setVolume } = usePlayer();
  const layout = useLayout();
  const repeatShown = showRepeatButton(layout.showRepeat, repeat);
  return (
    <>
      <PlaybackError />
      {layout.showScrubber && <Scrubber readOnly={!layout.canSeek} />}
      <div className={`kid-controls${layout.showPrevNext ? "" : " kid-controls-solo"}`}>
        {layout.showPrevNext && (
        <button type="button" className="kid-btn" aria-label="Previous track" onClick={previous}>
          <PrevIcon />
          <span>Previous</span>
        </button>
        )}
        <button type="button" className="kid-play-btn" aria-label={playing ? "Pause" : "Play"} aria-busy={status === "loading"} onClick={toggle}>
          {status === "loading" ? <Spinner /> : playing ? <PauseIcon /> : <PlayIcon />}
        </button>
        {layout.showPrevNext && (
        <button type="button" className="kid-btn" aria-label="Next track" onClick={next}>
          <NextIcon />
          <span>Next</span>
        </button>
        )}
      </div>
      {layout.showVolume && (
      <div className="kid-volume-bar">
        <button type="button" className="vol-step-btn" aria-label="Volume down" onClick={() => setVolume(volume - 10)}>Vol −</button>
        <div className="vol-meter">
          <div className="vol-fill" style={{ width: `${volume}%` }} />
        </div>
        <span className="vol-label">{volume}%</span>
        <button type="button" className="vol-step-btn" aria-label="Volume up" onClick={() => setVolume(volume + 10)}>Vol +</button>
      </div>
      )}
      {(layout.showSpeed || repeatShown || layout.showSleep) && (
        <div className="player-extras">
          {layout.showSpeed && <SpeedMenu />}
          {layout.showSleep && <SleepMenu />}
          {repeatShown && <RepeatButton />}
        </div>
      )}
    </>
  );
}
