import { ageShelfCards, resumePoint, thumbOf, titleOf } from "../lib/cards";
import { shelfList } from "../lib/childView";
import type { AgeShelf } from "../lib/libraryResponse";
import type { Card } from "../lib/types";
import { usePlayer } from "../player/PlayerContext";
import { Row } from "./Row";
import { useShelfSeed } from "./useShelfSeed";

/** Kid mode: big covers, one tap plays. No filters, sizes or menus. */
export function Shelf({ cards, curated = false, ageShelf, onMore }: { cards: Card[]; curated?: boolean; ageShelf?: AgeShelf; onMore?: () => void }) {
  const player = usePlayer();
  const list = shelfList(cards, curated);
  const seed = useShelfSeed(ageShelf);
  const picks = ageShelf && !curated ? ageShelfCards(ageShelf, list, seed) : [];
  // A row of one book is no choice at all.
  const picked = picks.length >= 2 ? picks : [];
  // A quiet button at the end; a parent's PIN opens the rest of the library.
  const more = onMore && (
    <div className="shelf-more">
      <button type="button" id="more-books-trigger" className="shelf-more-btn" onClick={onMore}>More books</button>
    </div>
  );

  const tap = (card: Card) => {
    if (player.card?.slug === card.slug) return player.toggle();
    const { index, position } = resumePoint(card);
    player.load(card, index, { autoplay: true, position });
  };

  if (!list.length) {
    return (
      <div className="panel empty-state">
        <p>No stories yet. Ask a parent to add some.</p>
        {more}
      </div>
    );
  }

  const story = (card: Card) => {
    const current = player.card?.slug === card.slug;
    return (
      <button
        type="button"
        className={`shelf-card${current ? " current" : ""}`}
        aria-pressed={current}
        aria-label={`Play ${titleOf(card)}`}
        onClick={() => tap(card)}
      >
        <img src={thumbOf(card)} alt="" loading="lazy" />
        <span className="shelf-title">{titleOf(card)}</span>
      </button>
    );
  };

  return (
    <>
    {picked.length > 0 && (
      <div className="home-rows">
        <Row title="Picked for you" items={picked} className="shelf-row">
          {(card) => <div key={card.slug} data-slug={card.slug}>{story(card)}</div>}
        </Row>
      </div>
    )}
    {picked.length > 0 && <h2 className="home-row-title">All stories</h2>}
    <ul className="shelf" aria-label="Stories">
      {list.map((card) => (
        <li key={card.slug} data-slug={card.slug}>{story(card)}</li>
      ))}
    </ul>
    {more}
    </>
  );
}
