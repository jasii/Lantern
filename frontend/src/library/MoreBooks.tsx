import { memo, useDeferredValue, useEffect, useMemo, useRef, useState } from "react";
import { api, getJson, sendJson } from "../lib/api";
import { canAddToShelf } from "../lib/childView";
import { availableAges, emptyMessage, filterCards, normalizeLanguages, thumbOf, titleOf, type Filters } from "../lib/cards";
import { createIdleTimer, MORE_BOOKS_IDLE_MS } from "../lib/idle";
import { addableCards, pageOf } from "../lib/moreBooks";
import type { Card } from "../lib/types";
import { InfoIcon } from "../components/Icons";
import { CardInfo } from "./CardInfo";
import { Pager } from "./Pager";
import { Toolbar } from "./Toolbar";

const START: Filters = { category: "all", collection: "", language: "all", age: "all", sort: "title", query: "", page: 1 };
// No Up Next for a child's shelf, and no collection tiles here.
const OMIT = ["up_next", "collections"];

interface TileProps {
  card: Card;
  adding: boolean;
  onAdd: (card: Card) => void;
}

/** One book: cover, a two-line title, and a button row pinned to the bottom so every tile in a row is as tall as the tallest. */
const MoreBooksTile = memo(function MoreBooksTile({ card, adding, onAdd }: TileProps) {
  const [showInfo, setShowInfo] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const title = titleOf(card);
  const closeInfo = (restoreFocus: boolean) => {
    setShowInfo(false);
    if (restoreFocus) trigger.current?.focus();
  };
  return (
    <article className="library-card more-books-card">
      <div className="more-books-cover">
        <img src={thumbOf(card)} alt="" loading="lazy" />
      </div>
      <div className="library-card-body">
        <h3 className="library-card-title" title={title}>{title}</h3>
        <div className="more-books-actions">
          <button ref={trigger} type="button" className="card-info-btn" title="Details" aria-label={`Details for ${title}`} onClick={() => setShowInfo(true)}>
            <InfoIcon />
          </button>
          {canAddToShelf(card) ? (
            <button type="button" className="card-open-btn" aria-label={`Add ${title} to the shelf`} disabled={adding} onClick={() => onAdd(card)}>
              Add to shelf
            </button>
          ) : (
            <span className="on-shelf-pill">On the shelf</span>
          )}
        </div>
      </div>
      {showInfo && <CardInfo card={card} detailsOnly onClose={closeInfo} onOpen={() => {}} onToggleUpNext={() => {}} />}
    </article>
  );
});

interface Props {
  /** Leaves the view: closed by the child, a quiet five minutes, or a refusal. */
  onClose: () => void;
}

/**
 * The whole library for a curated child, shown only right after a parent's PIN.
 * Books not on the shelf can be added; the view closes by itself after a quiet while.
 */
export function MoreBooks({ onClose }: Props) {
  const [cards, setCards] = useState<Card[] | null>(null);
  const [error, setError] = useState("");
  const [adding, setAdding] = useState<string | null>(null);
  const [filters, setFilters] = useState<Filters>(START);
  const heading = useRef<HTMLHeadingElement>(null);
  const close = useRef(onClose);
  close.current = onClose;

  useEffect(() => {
    let alive = true;
    getJson<{ cards?: Card[] }>("/api/library?all=1")
      .then((data) => alive && setCards(addableCards(data.cards || [])))
      .catch(() => alive && setError("Couldn't load more books. Try again."));
    return () => {
      alive = false;
    };
  }, []);

  // Nothing behind the dialog can be reached with Tab or a screen reader while it is open.
  const root = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const me = root.current;
    const others = me?.parentElement ? [...me.parentElement.children].filter((el): el is HTMLElement => el !== me && el instanceof HTMLElement && !el.inert) : [];
    others.forEach((el) => (el.inert = true));
    return () => others.forEach((el) => (el.inert = false));
  }, []);

  useEffect(() => {
    heading.current?.focus();
    const idle = createIdleTimer(MORE_BOOKS_IDLE_MS, () => close.current());
    const poke = () => idle.poke();
    const onKey = (e: KeyboardEvent) => {
      poke();
      // Escape inside the search bar or a details dialog closes just that, not the whole view.
      if (e.key === "Escape" && !(e.target as Element | null)?.closest?.(".search-modal, dialog")) close.current();
    };
    const events = ["pointerdown", "pointermove", "touchstart", "wheel", "scroll", "input"] as const;
    events.forEach((name) => window.addEventListener(name, poke, { passive: true, capture: true }));
    window.addEventListener("keydown", onKey);
    return () => {
      idle.stop();
      events.forEach((name) => window.removeEventListener(name, poke, { capture: true }));
      window.removeEventListener("keydown", onKey);
    };
  }, []);

  const languages = useMemo(() => [...new Set((cards || []).flatMap((c) => normalizeLanguages(c.card?.Languages)))].sort(), [cards]);
  const language = languages.includes(filters.language) ? filters.language : "all";
  const ages = useMemo(() => availableAges(cards || []), [cards]);
  const age = ages.includes(filters.age) ? filters.age : "all";
  const query = useDeferredValue(filters.query);
  const list = useMemo(
    () => (cards ? filterCards(cards, { ...filters, language, age, query }) : []),
    [cards, filters.category, filters.sort, language, age, query],
  );
  const { items, page, pages } = pageOf(list, filters.page);
  // Any change of filter goes back to page 1.
  const change = (patch: Partial<Filters>) => setFilters((f) => ({ ...f, page: 1, ...patch, collection: "" }));
  const goToPage = (n: number) => {
    setFilters((f) => ({ ...f, page: n }));
    root.current?.scrollTo({ top: 0 });
  };

  const add = async (card: Card) => {
    setAdding(card.slug);
    setError("");
    try {
      await sendJson("/api/household/children/me/shelf", "POST", { slug: card.slug });
      setCards((all) => all && all.map((c) => (c.slug === card.slug ? { ...c, onShelf: true } : c)));
    } catch {
      setError("That didn't work. Ask a grown-up to enter their PIN again.");
      api("/api/auth/me").catch(() => {});
    } finally {
      setAdding(null);
    }
  };

  return (
    <div ref={root} className="more-books" role="dialog" aria-modal="true" aria-labelledby="more-books-title">
      <div className="more-books-bar">
        <h2 id="more-books-title" ref={heading} tabIndex={-1}>More books</h2>
        <button type="button" className="primary-btn" onClick={onClose}>Done</button>
      </div>
      {error && <p className="form-error" role="alert">{error}</p>}
      {!cards && !error && <p className="summary-hint">Loading…</p>}
      {cards && !cards.length && <p className="summary-hint">There are no other books yet.</p>}
      {cards && cards.length > 0 && (
        <>
          <Toolbar cards={cards} languages={languages} ages={ages} filters={{ ...filters, language, age }} onChange={change} omit={OMIT} />
          <div className="library-grid more-books-grid" role="list" aria-label="All books">
            {items.map((card) => (
              <div key={card.slug} role="listitem" className="more-books-item">
                <MoreBooksTile card={card} adding={adding === card.slug} onAdd={add} />
              </div>
            ))}
          </div>
          <Pager page={page} pages={pages} total={list.length} onChange={goToPage} />
          {!list.length && (
            <div className="panel empty-state">
              <p>{emptyMessage(filters.query)}</p>
              <button type="button" className="back-btn" onClick={() => setFilters(START)}>Clear</button>
            </div>
          )}
        </>
      )}
    </div>
  );
}
