import { useCallback, useDeferredValue, useMemo, useRef } from "react";
import type { Navigate } from "../app/useRouter";
import type { useLibrary } from "../app/useLibrary";
import { BackIcon } from "../components/Icons";
import { LoadError } from "../components/LoadError";
import { availableAges, emptyMessage, filterCards, NO_FAMILY_MESSAGE, normalizeLanguages, type Filters } from "../lib/cards";
import { CardTile } from "./CardTile";
import { Collections } from "./Collections";
import { HomeRows } from "./HomeRows";
import { Pager } from "./Pager";
import { Shelf } from "./Shelf";
import { ShelfContext, ShelfToast, useCuratedShelves } from "./ShelfButton";
import { Toolbar } from "./Toolbar";

const PAGE_SIZE = 24;

interface Props {
  hidden: boolean;
  /** Kid mode: a shelf of big covers instead of the full library. */
  shelf?: boolean;
  /** Kid mode with a curated shelf: the parent's books in the parent's order. */
  curated?: boolean;
  /** The signed-in person, to find their own age shelf. */
  userId: string;
  /** Opens the parent-PIN step for "More books" (curated shelf only). */
  onMore?: () => void;
  library: ReturnType<typeof useLibrary>;
  filters: Filters;
  navigate: Navigate;
  onOpen: (slug: string) => void;
  /** Shows "Share with" in the card details. */
  serverAdmin?: boolean;
  /** The signed-in adult belongs to no family, so there is nothing to show yet. */
  noFamily?: boolean;
  /** A household adult is looking, not a child: books can be put on a child's shelf. */
  shelfAdult?: boolean;
}

export function LibraryView({ hidden, shelf = false, curated = false, userId, onMore, library, filters, navigate, onOpen, serverAdmin = false, noFamily = false, shelfAdult = false }: Props) {
  const { cards, toggleUpNext } = library;
  const curatedShelves = useCuratedShelves(shelfAdult, !hidden);
  const onEdited = useCallback(() => void library.refresh().catch(() => {}), [library.refresh]);
  const gridTitle = useRef<HTMLHeadingElement>(null);
  const grid = useRef<HTMLDivElement>(null);
  const backButton = useRef<HTMLButtonElement>(null);

  const languages = useMemo(() => [...new Set(cards.flatMap((c) => normalizeLanguages(c.card?.Languages)))].sort(), [cards]);
  // A language the library no longer has (old link) counts as "all".
  const language = languages.includes(filters.language) ? filters.language : "all";
  const ages = useMemo(() => availableAges(cards), [cards]);
  const age = ages.includes(filters.age) ? filters.age : "all";
  // Typing stays responsive while a big grid catches up.
  const query = useDeferredValue(filters.query);

  const list = useMemo(
    () => filterCards(cards, { ...filters, language, age, query }),
    [cards, filters.category, filters.collection, filters.sort, language, age, query],
  );

  // Any change of filter goes back to page 1.
  const setFilters = (change: Partial<Filters>, replace = false) =>
    navigate({ filters: { ...filters, page: 1, ...change } }, { replace });

  const q = query.trim().toLowerCase();
  const browsing = filters.category === "all" && language === "all" && age === "all" && !q;
  const collectionTiles = filters.category === "collections" && !filters.collection;
  const pages = Math.max(1, Math.ceil(list.length / PAGE_SIZE));
  const page = Math.min(filters.page, pages);

  const goToPage = (n: number) => {
    setFilters({ page: n });
    (browsing ? gridTitle : grid).current?.scrollIntoView({ behavior: "smooth", block: "start" });
  };

  // Nothing to show and the server could not be asked: say why and offer another go.
  if (library.loadError && library.loaded && !cards.length) {
    return (
      <section hidden={hidden} inert={hidden}>
        <LoadError message={library.loadError} onRetry={library.retry} />
      </section>
    );
  }

  // Neither the saved copy nor the server has answered: nothing is known to be empty yet.
  if (!library.loaded && !cards.length) return <section hidden={hidden} inert={hidden} />;

  if (shelf) {
    return (
      <section hidden={hidden} inert={hidden}>
        <Shelf cards={cards} curated={curated} ageShelf={library.ageShelves.find((s) => s.childId === userId)} onMore={curated ? onMore : undefined} />
      </section>
    );
  }

  return (
    <ShelfContext.Provider value={curatedShelves}>
    <section hidden={hidden} inert={hidden}>
      <Toolbar cards={cards} languages={languages} ages={ages} filters={{ ...filters, language, age }} onChange={setFilters} />

      {browsing && <HomeRows cards={cards} ageShelves={library.ageShelves} onOpen={onOpen} onToggleUpNext={toggleUpNext} serverAdmin={serverAdmin} onEdited={onEdited} />}
      {browsing && list.length > 0 && <h2 ref={gridTitle} className="home-row-title">All cards</h2>}

      {filters.collection && (
        <div className="collection-bar">
          <button ref={backButton} type="button" className="back-btn" onClick={() => setFilters({ collection: "" })}>
            <BackIcon />
            <span>Collections</span>
          </button>
          <h2 className="home-row-title">{filters.collection}</h2>
        </div>
      )}

      <div ref={grid} className="library-grid">
        {collectionTiles ? (
          <Collections
            cards={list}
            query={q}
            covers={library.collectionCovers}
            thumbCovers={library.collectionThumbCovers}
            onSelect={(name) => {
              // The search found this collection; show all of it.
              setFilters({ collection: name, query: "" });
              window.scrollTo({ top: 0 });
              requestAnimationFrame(() => backButton.current?.focus({ preventScroll: true }));
            }}
          />
        ) : (
          list
            .slice((page - 1) * PAGE_SIZE, page * PAGE_SIZE)
            .map((card) => <CardTile key={card.slug} card={card} onOpen={onOpen} onToggleUpNext={toggleUpNext} serverAdmin={serverAdmin} onEdited={onEdited} />)
        )}
      </div>

      {!collectionTiles && <Pager page={page} pages={pages} total={list.length} onChange={goToPage} />}
      {!list.length && (
        <div className="panel empty-state">
          <p>{noFamily && !cards.length ? NO_FAMILY_MESSAGE : emptyMessage(filters.query)}</p>
          {(q || language !== "all" || age !== "all" || filters.category !== "all") && (
            <button type="button" className="back-btn" onClick={() => setFilters({ query: "", language: "all", age: "all", sort: "title", category: "all", collection: "" }, true)}>Clear</button>
          )}
        </div>
      )}
      <ShelfToast />
    </section>
    </ShelfContext.Provider>
  );
}
