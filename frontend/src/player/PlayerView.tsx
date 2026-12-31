import { ArchiveDownload } from "../components/ArchiveDownload";
import { ArchiveDownloadIcon, BackIcon } from "../components/Icons";
import { DEFAULT_ICON, thumbOf, trackIcon, tracksDuration } from "../lib/cards";
import { formatBytes, formatTime, padTrack } from "../lib/format";
import { categoryClass } from "../lib/theme";
import type { Card } from "../lib/types";
import { OfflineButton } from "../offline/OfflineButton";
import { Manifest } from "./Manifest";
import { useLayout } from "./layoutContext";
import { usePlayer } from "./PlayerContext";
import { PlayerPanel } from "./PlayerPanel";
import { TrackList } from "./TrackList";

interface Props {
  card: Card;
  hidden: boolean;
  onBack: () => void;
  /** Stops the book and leaves the player. */
  onClose: () => void;
}

export function PlayerView({ card, hidden, onBack, onClose }: Props) {
  const player = usePlayer();
  const layout = useLayout();
  // Until the card is loaded into the player, show its first track.
  const loaded = player.card?.slug === card.slug;
  const index = loaded ? player.index : 0;
  const track = card.tracks[index];
  const icon = track ? trackIcon(card, index) : DEFAULT_ICON;
  const meta = card.card ?? {};

  const details: [string, string | number][] = [
    ["Author", meta.Author || "—"],
    ["Card ID", meta.CardID || "—"],
    ["Languages", meta.Languages || "—"],
    ["Version", meta.Version || "—"],
    ["Tracks", card.tracks.length],
    ["Duration", formatTime(tracksDuration(card))],
  ];

  return (
    <section hidden={hidden} inert={hidden}>
      <div className="detail-bar">
        <button type="button" className="back-btn" onClick={onBack}>
          <BackIcon />
          <span>Library</span>
        </button>
      </div>

      <div className="layout">
        <section className="card-column">
          <div className="card-hero">
            <div className="cover-frame">
              <img src={thumbOf(card)} alt="Card cover" />
              <span className="card-id-badge">ID: {meta.CardID || card.slug}</span>
            </div>
            {layout.showTrackIcon && (
            <div className="pixel-screen" aria-label="Active track icon display">
              <div className="pixel-screen-header">
                <span className="pixel-dot" />
                <span>TRACK {padTrack(track?.num ?? 1)}</span>
              </div>
              <div className="pixel-canvas-wrap">
                <img src={icon} alt="Active track icon" className="pixel-icon-lg" />
              </div>
              <div className="pixel-track-title">{track?.title}</div>
            </div>
            )}
          </div>

          <section className="panel metadata-panel">
            <div className="panel-header">
              <h2>About This Card</h2>
              <span className={`category-pill ${categoryClass(meta.Category || "story")}`}>{meta.Category || "story"}</span>
            </div>
            <p className="card-description">{meta.Description}</p>
            <dl className="meta-grid parent-only">
              {details.map(([name, value]) => (
                <div className="meta-item" key={name}>
                  <dt>{name}</dt>
                  <dd>{name === "Card ID" ? <code>{value}</code> : value}</dd>
                </div>
              ))}
            </dl>
            <div className="card-files">
              <OfflineButton slug={card.slug} row />
              {/* Not while the view is hidden: an open dialog must not be left over another page. */}
              {card.downloadUrl && !hidden && (
                <ArchiveDownload card={card} className="file-row">
                  <ArchiveDownloadIcon />
                  <span>Download .7z</span>
                  <span className="summary-hint">{formatBytes(card.archiveSize)}</span>
                </ArchiveDownload>
              )}
            </div>
          </section>

          <Manifest card={card} />
        </section>

        <section className="player-column">
          <PlayerPanel card={card} index={index} onClose={onClose} />
          {layout.showTrackList && <TrackList card={card} />}
        </section>
      </div>
    </section>
  );
}
