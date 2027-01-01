import { useEffect, useMemo, useRef, useState } from "react";
import { ChipStrip } from "../components/ChipStrip";
import { SearchIcon } from "../components/Icons";
import { categoryOf, languageLabel, SORTS, type Filters, type SortKey } from "../lib/cards";
import { categoryClass } from "../lib/theme";
import type { Card } from "../lib/types";

interface Props {
  cards: Card[];
  languages: string[];
  /** Age groups to offer; the field is left out when there are none. */
  ages: string[];
  filters: Filters;
  onChange: (change: Partial<Filters>, replace?: boolean) => void;
  /** Category chips to leave out (the child's "More books" has no Up Next or collection tiles). */
  omit?: string[];
}

const chipLabel = (c: string) => (c === "all" ? "All" : c === "up_next" ? "Up Next" : c.charAt(0).toUpperCase() + c.slice(1));

export function Toolbar({ cards, languages, ages, filters, onChange, omit = [] }: Props) {
  const chips = useMemo(() => {
    const categories = [...new Set(cards.map(categoryOf).filter(Boolean))].sort();
    const collections = cards.some((c) => c.collections?.length) ? ["collections"] : [];
    return ["all", "up_next", ...collections, ...categories].filter((c) => !omit.includes(c));
  }, [cards, omit]);

  const [searching, setSearching] = useState(false);
  const query = filters.query.trim();
  const refined = filters.language !== "all" || filters.age !== "all" || filters.sort !== "title";
  const clear = () => onChange({ query: "", language: "all", age: "all", sort: "title" }, true);

  return (
    <div className="library-toolbar panel">
      <ChipStrip className="category-filters" selected={filters.category}>
        {chips.map((c) => (
          <button key={c} type="button" className={`chip-btn ${categoryClass(c)}${filters.category === c ? " active" : ""}`} onClick={() => onChange({ category: c, collection: "" })}>
            {chipLabel(c)}
          </button>
        ))}
      </ChipStrip>
      <div className="search-group">
        <button type="button" className={`search-btn${query || refined ? " active" : ""}`} aria-label={query ? `Search: ${query}` : "Search and filter"} aria-haspopup="dialog" onClick={() => setSearching(true)}>
          <SearchIcon />
          <span className="search-btn-label">{query || "Search"}</span>
          {refined && <span className="search-btn-dot" aria-hidden="true" />}
        </button>
        {(query || refined) && !searching && (
          <button type="button" className="search-clear" aria-label="Clear search and filters" title="Clear search and filters" onClick={clear}>
            &times;
          </button>
        )}
      </div>
      {searching && <SearchModal languages={languages} ages={ages} filters={filters} onChange={onChange} onClear={clear} onClose={() => setSearching(false)} />}
    </div>
  );
}

interface ModalProps extends Pick<Props, "languages" | "ages" | "filters" | "onChange"> {
  onClear: () => void;
  onClose: () => void;
}

function SearchModal({ languages, ages, filters, onChange, onClear, onClose }: ModalProps) {
  const form = useRef<HTMLFormElement>(null);
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && onClose();
    // A tap anywhere else closes the bar (click, not pointerdown, so scrolling the results keeps it open).
    const onClick = (e: MouseEvent) => {
      const target = e.target as Element;
      if (!form.current?.contains(target) && !target.closest(".search-btn")) onClose();
    };
    document.addEventListener("keydown", onKey);
    document.addEventListener("click", onClick);
    return () => {
      document.removeEventListener("keydown", onKey);
      document.removeEventListener("click", onClick);
    };
  }, [onClose]);

  // Bring the results up under the bar so they are not hidden below the keyboard.
  useEffect(() => {
    if (filters.query.trim()) document.querySelector(".library-grid")?.scrollIntoView({ block: "start" });
  }, [filters.query]);

  return (
    // No dimming and no click-blocking backdrop: the results stay visible and usable behind the bar.
    <div className="modal-backdrop modal-top" role="dialog" aria-label="Search library">
      <form ref={form} className="modal-card search-modal panel" onSubmit={(e) => { e.preventDefault(); onClose(); }}>
        <div className="search-modal-top">
          <div className="search-wrap">
            <SearchIcon />
            <input type="search" autoFocus enterKeyHint="search" aria-label="Search library" placeholder="Search stories, authors, tracks..." value={filters.query} onChange={(e) => onChange({ query: e.target.value }, true)} />
          </div>
          {/* The one clear control while the bar is open. Disabled, not removed, when there is nothing to clear: a removed button would count as an outside tap. */}
          <button type="button" className="search-clear" aria-label="Clear search and filters" title="Clear search and filters" disabled={!filters.query && filters.language === "all" && filters.age === "all" && filters.sort === "title"} onClick={onClear}>
            &times;
          </button>
          <button type="submit" className="primary-btn">Done</button>
        </div>
        <div className="search-modal-row">
          <label>
            <span className="summary-hint">Language</span>
            <select className="select-input" value={filters.language} onChange={(e) => onChange({ language: e.target.value })}>
              <option value="all">All Languages</option>
              {languages.map((code) => (
                <option key={code} value={code}>{languageLabel(code)}</option>
              ))}
            </select>
          </label>
          {ages.length > 0 && (
            <label>
              <span className="summary-hint">Age</span>
              <select className="select-input" value={filters.age} onChange={(e) => onChange({ age: e.target.value })}>
                <option value="all">All Ages</option>
                {ages.map((id) => (
                  <option key={id} value={id}>Ages {id}</option>
                ))}
              </select>
            </label>
          )}
          <label>
            <span className="summary-hint">Sort</span>
            <select className="select-input" value={filters.sort} onChange={(e) => onChange({ sort: e.target.value as SortKey })}>
              {Object.entries(SORTS).map(([key, label]) => (
                <option key={key} value={key}>{label}</option>
              ))}
            </select>
          </label>
        </div>
      </form>
    </div>
  );
}
