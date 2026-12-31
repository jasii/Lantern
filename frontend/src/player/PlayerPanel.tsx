import { CloseIcon } from "../components/Icons";
import { DEFAULT_ICON, trackIcon } from "../lib/cards";
import type { Card } from "../lib/types";
import { Controls } from "./Controls";
import { useLayout } from "./layoutContext";

interface Props {
  card: Card;
  index: number;
  /** Ends playback and leaves the player; no button without it. */
  onClose?: () => void;
}

/** The track that is on, with the controls the layout shows. */
export function PlayerPanel({ card, index, onClose }: Props) {
  const layout = useLayout();
  const track = card.tracks[index];
  return (
    <div className={`panel player-panel${layout.preset === "driving" ? " player-driving" : ""}`}>
      <div className="now-playing">
        {layout.showTrackIcon && (
          <div className="now-playing-icon-box">
            <img src={track ? trackIcon(card, index) : DEFAULT_ICON} alt="Track icon" className="pixel-icon-md" />
          </div>
        )}
        <div className="now-playing-info">
          <span className="now-playing-kicker">{track && `Track ${track.num} of ${card.tracks.length}`}</span>
          <h2 className="now-playing-title">{track?.title}</h2>
          <p className="now-playing-sub">{card.card?.Title}</p>
        </div>
        {onClose && (
          <button type="button" className="mini-btn now-playing-close" aria-label="Stop and close" title="Stop and close" onClick={onClose}>
            <CloseIcon />
          </button>
        )}
      </div>
      <Controls />
    </div>
  );
}
