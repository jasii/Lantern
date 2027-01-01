import { usePlayer } from "../player/PlayerContext";
import { useAudioTime } from "../player/useAudioTime";
import { trackIcon } from "../lib/cards";
import { formatLeft } from "../lib/sleepTimer";
import { PlaybackError } from "../player/PlaybackError";
import { SleepMenu } from "../player/SleepMenu";
import { NextIcon, PauseIcon, PlayIcon, PrevIcon, StopIcon } from "./Icons";
import { Spinner } from "./Spinner";

// Its own component so only this bar re-renders as the track plays.
function MiniProgress() {
  const { audio, card, index } = usePlayer();
  const { time, duration } = useAudioTime(audio, card?.tracks[index]);
  const percent = duration > 0 ? Math.min(100, (time / duration) * 100) : 0;
  return (
    <div className="mini-progress" aria-hidden="true">
      <div className="mini-progress-fill" style={{ width: `${percent}%` }} />
    </div>
  );
}

interface Props {
  onOpen: (slug: string) => void;
  /** Ends playback, which also takes this bar away. */
  onStop: () => void;
}

export function MiniPlayer({ onOpen, onStop }: Props) {
  const { card, index, playing, status, sleep, toggle, previous, next } = usePlayer();
  const track = card?.tracks[index];
  if (!card || !track) return null;
  const open = () => onOpen(card.slug);

  return (
    <div className="mini-player">
      <MiniProgress />
      <div className="mini-player-inner">
        <div
          className="mini-left"
          role="button"
          tabIndex={0}
          aria-label="Open player"
          onClick={open}
          onKeyDown={(e) => {
            if (e.key === "Enter" || e.key === " ") {
              e.preventDefault();
              open();
            }
          }}
        >
          <img src={trackIcon(card, index)} alt="" className="pixel-icon-sm" />
          <div className="mini-text">
            <div className="mini-title">{track.title}</div>
            <div className="mini-sub">{`${card.card?.Title || ""} · Track ${track.num}`}
              {sleep && ` · Bedtime ${formatLeft(sleep.secondsLeft * 1000)}`}</div>
          </div>
        </div>
        <SleepMenu compact />
        <button type="button" className="mini-btn mini-skip" aria-label="Previous track" title="Previous track" onClick={previous}>
          <PrevIcon />
        </button>
        <button type="button" className="play-btn mini" aria-label={playing ? "Pause" : "Play"} aria-busy={status === "loading"} onClick={toggle}>
          {status === "loading" ? <Spinner /> : playing ? <PauseIcon /> : <PlayIcon />}
        </button>
        <button type="button" className="mini-btn mini-skip" aria-label="Next track" title="Next track" onClick={next}>
          <NextIcon />
        </button>
        <button type="button" className="mini-btn" aria-label="Stop" title="Stop" onClick={onStop}>
          <StopIcon />
        </button>
      </div>
      <PlaybackError compact />
    </div>
  );
}
