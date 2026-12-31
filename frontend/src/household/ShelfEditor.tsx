import { useMemo, useState } from "react";
import { Cover } from "../admin/bits";
import { titleOf } from "../lib/cards";
import { addToList, moveItem, removeFromList } from "../lib/households";
import type { PickCard } from "../lib/types";

interface Props {
  slugs: string[];
  /** The whole library the picker searches. */
  cards: PickCard[];
  onChange: (slugs: string[]) => void;
}

/** A child's curated shelf: books in order, with a search to add more. Reorders with the arrow buttons. */
export function ShelfEditor({ slugs, cards, onChange }: Props) {
  const [query, setQuery] = useState("");
  const bySlug = useMemo(() => new Map(cards.map((c) => [c.slug, c])), [cards]);

  const matches = useMemo(() => {
    const q = query.trim().toLowerCase();
    return cards
      .filter((c) => !slugs.includes(c.slug) && c.tracks.length > 0)
      .filter((c) => !q || `${titleOf(c)} ${c.card?.Author ?? ""}`.toLowerCase().includes(q))
      .sort((a, b) => titleOf(a).localeCompare(titleOf(b)))
      .slice(0, 30);
  }, [cards, slugs, query]);

  return (
    <div className="fam-shelf">
      {slugs.length === 0 ? (
        <p className="adm-empty">Nothing on the shelf yet. With the shelf on, they see no books until you add some.</p>
      ) : (
        <ol className="fam-shelf-list" aria-label="Books on the shelf, in order">
          {slugs.map((slug, i) => {
            const card = bySlug.get(slug);
            const title = card ? titleOf(card) : slug;
            return (
              <li key={slug}>
                <Cover url={card?.thumbUrl || card?.coverUrl} />
                <span className="fam-shelf-title">{title}</span>
                <button type="button" className="back-btn" aria-label={`Move ${title} up`} disabled={i === 0} onClick={() => onChange(moveItem(slugs, i, i - 1))}>↑</button>
                <button type="button" className="back-btn" aria-label={`Move ${title} down`} disabled={i === slugs.length - 1} onClick={() => onChange(moveItem(slugs, i, i + 1))}>↓</button>
                <button type="button" className="back-btn" aria-label={`Remove ${title}`} onClick={() => onChange(removeFromList(slugs, slug))}>Remove</button>
              </li>
            );
          })}
        </ol>
      )}
      <label>
        <span>Find a book to add</span>
        <input type="search" placeholder="Search the library" value={query} onChange={(e) => setQuery(e.target.value)} />
      </label>
      <ul className="fam-shelf-results" aria-label="Books you can add">
        {matches.map((c) => (
          <li key={c.slug}>
            <Cover url={c.thumbUrl || c.coverUrl} />
            <span className="fam-shelf-title">{titleOf(c)}{c.card?.Author && <small>{c.card.Author}</small>}</span>
            <button type="button" className="primary-btn" aria-label={`Add ${titleOf(c)}`} onClick={() => onChange(addToList(slugs, c.slug))}>Add</button>
          </li>
        ))}
        {matches.length === 0 && <li className="adm-empty">{query.trim() ? "No books match." : "Every book is already on the shelf."}</li>}
      </ul>
    </div>
  );
}
