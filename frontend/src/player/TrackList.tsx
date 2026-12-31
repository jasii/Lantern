import { trackIcon } from "../lib/cards";
import { formatTime, padTrack } from "../lib/format";
import type { Card } from "../lib/types";
import { usePlayer } from "./PlayerContext";

export function TrackList({ card }: { card: Card }) {
  const { card: playing, index, load } = usePlayer();
  return (
    <div className="panel tracklist-panel">
      <div className="panel-header">
        <h2>Tracks</h2>
        <span className="tracklist-hint">Tap any track to play</span>
      </div>
      <ol className="track-list">
        {card.tracks.map((track, i) => (
          <li key={i}>
            <button
              type="button"
              className={`track-row${playing?.slug === card.slug && i === index ? " active" : ""}`}
              aria-current={playing?.slug === card.slug && i === index ? "true" : undefined}
              onClick={() => load(card, i, { autoplay: true })}
            >
              <span className="track-num">{padTrack(track.num)}</span>
              <span className="track-icon-wrap">
                <img src={trackIcon(card, i)} alt="" className="pixel-icon-sm" loading="lazy" />
              </span>
              <span className="track-info">
                <span className="track-title">{track.title}</span>
              </span>
              <span className="track-duration">{formatTime(track.duration)}</span>
            </button>
          </li>
        ))}
      </ol>
    </div>
  );
}
