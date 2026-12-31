import { memo, useRef, useState } from "react";
import { CardInfo } from "./CardInfo";
import { ShelfButton } from "./ShelfButton";
import { ScrollText } from "../components/ScrollText";
import { BookmarkIcon, InfoIcon } from "../components/Icons";
import { languageLabel, normalizeLanguages, progressInfo, ringDash, thumbOf, titleOf, tracksDuration, upNextLabel } from "../lib/cards";
import { formatBytes, formatLeft, formatTime } from "../lib/format";
import { categoryClass } from "../lib/theme";
import type { Card } from "../lib/types";

export interface TileActions {
  onOpen: (slug: string) => void;
  onToggleUpNext: (card: Card) => void;
  /** The server admin sees "Share with" in the card details. */
  serverAdmin?: boolean;
  /** Called after the server admin edits a card's details, so the library can load the new ones. */
  onEdited?: () => void;
}

type Props = TileActions & { card: Card; showProgress?: boolean };

const RING_RADIUS = 15;

/** Continue tiles: a ring on the cover shows how far through the card the listener is. */
function ProgressRing({ card }: { card: Card }) {
  const { fraction, left } = progressInfo(card);
  const percent = Math.round(fraction * 100);
  return (
    <span className="card-ring" role="img" aria-label={`${percent}% listened, ${formatLeft(left)}`}>
      <svg viewBox="0 0 36 36" aria-hidden="true">
        <circle className="card-ring-track" cx="18" cy="18" r={RING_RADIUS} />
        <circle className="card-ring-fill" cx="18" cy="18" r={RING_RADIUS} strokeDasharray={ringDash(fraction, RING_RADIUS)} />
      </svg>
      <span className="card-ring-text" aria-hidden="true">{percent}%</span>
    </span>
  );
}

// Re-renders only when its own card changes. The callbacks it gets only use the slug or card passed in.
export const CardTile = memo(
  function CardTile({ card, showProgress = false, onOpen, onToggleUpNext, serverAdmin = false, onEdited }: Props) {
    const open = () => onOpen(card.slug);
    const [showInfo, setShowInfo] = useState(false);
    const infoTrigger = useRef<HTMLButtonElement>(null);
    // Safari does not focus a button on click, so hand focus back to the Details button by hand.
    const closeInfo = (restoreFocus: boolean) => {
      setShowInfo(false);
      if (restoreFocus) infoTrigger.current?.focus();
    };
    const languages = normalizeLanguages(card.card?.Languages).filter((l) => l === "en" || l === "es").sort();
    const upNextText = upNextLabel(card);
    // The Open button's name starts with its visible text and adds the title and badge for screen readers.
    const badge = `${card.tracks.length} tracks · ${formatTime(tracksDuration(card))}`;

    return (
      <article className="library-card" data-slug={card.slug}>
        <div className="library-card-cover-wrap">
          {/* A click target for mouse and touch only: the "Open" button below is the one keyboard stop. */}
          <div className="library-card-cover" onClick={open}>
            <img src={thumbOf(card)} alt="" loading="lazy" />
            <span className="card-id-badge">{badge}</span>
          </div>
          {showProgress && <ProgressRing card={card} />}
        </div>
        <div className="library-card-body">
          <div className="library-card-meta-row">
            <div className="library-card-pills">
              <span className={`category-pill ${categoryClass(card.card?.Category || "story")}`}>{card.card?.Category || "story"}</span>
              {languages.map((l) => (
                <span key={l} className="lang-pill">{languageLabel(l)}</span>
              ))}
            </div>
            <span className="summary-hint parent-only">{formatBytes(card.archiveSize)}</span>
          </div>
          <h3 className="library-card-title">{titleOf(card)}</h3>
          <ScrollText as="p" className="library-card-author">{card.card?.Author}</ScrollText>
          <div className="library-card-actions">
            <button type="button" className="card-open-btn" aria-label={`Open ${titleOf(card)}, ${badge}`} onClick={open}>Open</button>
            <button type="button" className={`card-upnext-btn${card.inUpNext ? " active" : ""}`} title={upNextText} aria-label={upNextText} onClick={() => onToggleUpNext(card)}>
              <BookmarkIcon filled={!!card.inUpNext} />
            </button>
            <ShelfButton card={card} />
            <button ref={infoTrigger} type="button" className="card-info-btn" title="Details" aria-label="Details" onClick={() => setShowInfo(true)}>
              <InfoIcon />
            </button>
          </div>
        </div>
        {showInfo && <CardInfo card={card} onClose={closeInfo} onOpen={onOpen} onToggleUpNext={onToggleUpNext} serverAdmin={serverAdmin} onEdited={onEdited} />}
      </article>
    );
  },
  (a, b) => a.card === b.card && a.showProgress === b.showProgress && a.serverAdmin === b.serverAdmin,
);
