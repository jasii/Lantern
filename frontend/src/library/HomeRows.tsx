import { useMemo } from "react";
import { ageShelfCards, byLastPlayed, byTitle, isInProgress, showRecentlyAdded } from "../lib/cards";
import type { AgeShelf } from "../lib/libraryResponse";
import type { Card } from "../lib/types";
import { CardTile, type TileActions } from "./CardTile";
import { Row } from "./Row";
import { useShelfSeed } from "./useShelfSeed";

export function HomeRows({ cards, ageShelves, ...actions }: TileActions & { cards: Card[]; ageShelves: AgeShelf[] }) {
  const seed = useShelfSeed(ageShelves);
  const rows = useMemo(
    (): { key: string; title: string; items: Card[]; showProgress?: boolean }[] => [
      { key: "continue", title: "Continue listening", items: cards.filter(isInProgress).sort(byLastPlayed), showProgress: true },
      { key: "up-next", title: "Up Next", items: cards.filter((c) => c.inUpNext).sort(byTitle) },
      {
        key: "recent",
        title: "Recently added",
        items: showRecentlyAdded(cards.length) ? [...cards].sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0)).slice(0, 20) : [],
      },
      ...ageShelves.map((shelf) => ({ key: `for:${shelf.childId}`, title: `For ${shelf.name}`, items: ageShelfCards(shelf, cards, seed) })),
    ],
    [cards, ageShelves, seed],
  );
  return (
    <div className="home-rows">
      {rows.map(
        ({ key, title, items, showProgress }) =>
          items.length > 0 && (
            <Row key={key} title={title} items={items}>
              {(card) => <CardTile key={card.slug} card={card} showProgress={showProgress} {...actions} />}
            </Row>
          ),
      )}
    </div>
  );
}
