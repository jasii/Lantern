import { DEFAULT_ICON } from "../lib/cards";
import { collectionThumb, type CollectionCovers } from "../lib/libraryResponse";
import type { Card } from "../lib/types";

/** One tile per collection among the cards that pass the language filter and search. */
export function Collections({
  cards,
  query,
  covers = {},
  thumbCovers = {},
  onSelect,
}: {
  cards: Card[];
  query: string;
  covers?: CollectionCovers;
  thumbCovers?: CollectionCovers;
  onSelect: (name: string) => void;
}) {
  const groups = new Map<string, Card[]>();
  cards.forEach((card) =>
    card.collections?.forEach((name) => {
      if (!groups.has(name)) groups.set(name, []);
      groups.get(name)!.push(card);
    }),
  );
  // Searching "marvel" should not also list every other collection those cards are in.
  const named = [...groups.keys()].filter((name) => query && name.toLowerCase().includes(query));
  const names = (named.length ? named : [...groups.keys()]).sort((a, b) => a.localeCompare(b));

  return names.map((name) => {
    const items = groups.get(name)!;
    return (
      <button key={name} type="button" className="library-card collection-card" onClick={() => onSelect(name)}>
        <span className="library-card-cover">
          <img src={collectionThumb(name, thumbCovers, covers, items) || DEFAULT_ICON} alt="" loading="lazy" />
        </span>
        <span className="library-card-body">
          <span className="library-card-title">{name}</span>
          <span className="library-card-author">{items.length} {items.length === 1 ? "card" : "cards"}</span>
        </span>
      </button>
    );
  });
}
