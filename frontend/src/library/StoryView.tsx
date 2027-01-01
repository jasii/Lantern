import { resumePoint, thumbOf, titleOf } from "../lib/cards";
import { formatTime } from "../lib/format";
import { Spinner } from "../components/Spinner";
import { PauseIcon, PlayIcon } from "../components/Icons";
import { PlaybackError } from "../player/PlaybackError";
import { usePlayer } from "../player/PlayerContext";
import { useAudioTime } from "../player/useAudioTime";
import type { Card } from "../lib/types";

// Its own component so only the bar re-renders as the track plays.
function Progress({ card }: { card: Card }) {
  const { audio, index } = usePlayer();
  const track = card.tracks[index];
  const { time, duration } = useAudioTime(audio, track);
  const length = duration || track?.duration || 0;
  const percent = length > 0 ? Math.min(100, (time / length) * 100) : 0;
  return (
    <div className="story-progress">
      <div
        className="story-progress-bar"
        role="progressbar"
        aria-label="Track progress"
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={Math.round(percent)}
      >
        <div className="story-progress-fill" style={{ width: `${percent}%` }} />
      </div>
      <span className="time-label">{formatTime(time)} / {formatTime(length)}</span>
    </div>
  );
}

interface Props {
  /** The one book this child is locked to; null when it is not in the library. */
  card: Card | null;
  /** The library has answered, so a missing book is really missing. */
  loaded: boolean;
}

/** Story lock: one big cover, play, pause and resume, and the progress of the track. Nothing else. */
export function StoryView({ card, loaded }: Props) {
  const player = usePlayer();

  if (!card) {
    if (!loaded) return null;
    return (
      <div className="panel empty-state">
        <p>Ask a grown-up to pick a story.</p>
      </div>
    );
  }

  const here = player.card?.slug === card.slug;
  const tap = () => {
    if (here) return player.toggle();
    const { index, position } = resumePoint(card);
    player.load(card, index, { autoplay: true, position });
  };
  const track = card.tracks[here ? player.index : 0];
  const playing = here && player.playing;

  return (
    <section className="story-view" aria-label={titleOf(card)}>
      <img className="story-cover" src={thumbOf(card)} alt="" />
      <h2 className="story-title">{titleOf(card)}</h2>
      {track && (
        <p className="summary-hint">Track {track.num} of {card.tracks.length}</p>
      )}
      <PlaybackError />
      {here && <Progress card={card} />}
      <button
        type="button"
        className="kid-play-btn"
        aria-label={playing ? "Pause" : here ? "Resume" : "Play"}
        aria-busy={here && player.status === "loading"}
        onClick={tap}
      >
        {here && player.status === "loading" ? <Spinner /> : playing ? <PauseIcon /> : <PlayIcon />}
      </button>
    </section>
  );
}
