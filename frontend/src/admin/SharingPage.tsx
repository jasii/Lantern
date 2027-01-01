import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { LoadError } from "../components/LoadError";
import { Loading } from "../components/Loading";
import { ADD_CARDS_CHOICES, type AddCards } from "../lib/addCards";
import { getJson, sendJson } from "../lib/api";
import { pickedFirst, withItem, type HouseholdSharing } from "../lib/sharing";
import { Cover, Empty } from "./bits";

interface PageProps {
  familyId: string;
  onClose: () => void;
  onSaved: () => void;
}

/** The page with what one family is given: new cards automatically, whole collections, and single cards. */
export function SharingPage({ familyId, onClose, onSaved }: PageProps) {
  const [sharing, setSharing] = useState<HouseholdSharing | null>(null);
  const [error, setError] = useState("");
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let stale = false;
    getJson<HouseholdSharing>(`/api/admin/households/${encodeURIComponent(familyId)}/sharing`).then(
      (mine) => !stale && setSharing(mine),
      (err: Error) => !stale && setError(err.message),
    );
    return () => {
      stale = true;
    };
  }, [familyId, attempt]);

  if (sharing) return <SharingForm sharing={sharing} onClose={onClose} onSaved={onSaved} />;
  return (
    <div className="child-page">
      <header className="child-head"><h2>Sharing</h2></header>
      {error ? <LoadError message={error} onRetry={() => { setError(""); setAttempt((n) => n + 1); }} /> : <Loading />}
    </div>
  );
}

export function SharingForm({ sharing, onClose, onSaved }: { sharing: HouseholdSharing; onClose: () => void; onSaved: () => void }) {
  const heading = useRef<HTMLHeadingElement>(null);
  const listBox = useRef<HTMLFieldSetElement>(null);
  const [auto, setAuto] = useState(sharing.autoNewCards);
  const [addCards, setAddCards] = useState<AddCards | undefined>(sharing.addCards);
  const [collections, setCollections] = useState(sharing.collections);
  const [cards, setCards] = useState(sharing.cards);
  const [tab, setTab] = useState<"collections" | "cards">("collections");
  const [query, setQuery] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => heading.current?.focus({ preventScroll: true }), []);

  // Sorted once, so a row stays where it is when it is ticked.
  const choices = useMemo(() => {
    const keys = new Set(sharing.collections);
    const slugs = new Set(sharing.cards);
    return {
      collections: pickedFirst(sharing.choices.collections, (c) => keys.has(c.key)),
      library: pickedFirst(sharing.choices.library, (b) => slugs.has(b.slug)),
    };
  }, [sharing]);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError("");
    try {
      await sendJson(`/api/admin/households/${encodeURIComponent(sharing.id)}/sharing`, "PUT", { autoNewCards: auto, collections, cards, addCards });
      onSaved();
      onClose();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  // The tools stay on screen far down the list: a new list then shows from its start.
  const toListTop = () => {
    const box = listBox.current;
    if (box && box.getBoundingClientRect().top < 0) box.scrollIntoView({ block: "start" });
  };
  const showTab = (next: typeof tab) => {
    setTab(next);
    toListTop();
  };

  const pickedKeys = useMemo(() => new Set(collections), [collections]);
  const pickedSlugs = useMemo(() => new Set(cards), [cards]);
  const q = query.trim().toLowerCase();
  const shownCollections = choices.collections.filter((c) => c.name.toLowerCase().includes(q));
  const shownCards = choices.library.filter((b) => `${b.title} ${b.author}`.toLowerCase().includes(q));
  const onCollections = tab === "collections";
  const none = (onCollections ? shownCollections : shownCards).length === 0;
  const searchLabel = onCollections ? "Search collections" : "Search cards";

  return (
    <div className="child-page sharing-page">
      <header className="child-head"><h2 ref={heading} tabIndex={-1}>Cards for {sharing.name}</h2></header>
      <form className="stack-form child-form" onSubmit={submit}>
        <div className="child-cols">
          <fieldset className="adm-rules">
            <legend>New cards</legend>
            <label className="adm-check">
              <input type="checkbox" checked={auto} onChange={(e) => setAuto(e.target.checked)} />
              <span>Gets new cards automatically</span>
            </label>
          </fieldset>
          <fieldset className="adm-rules">
            <legend>Parents adding cards</legend>
            <div className="adm-field">
              <div className="adm-seg" role="group" aria-label="Parents adding cards">
                {ADD_CARDS_CHOICES.map((c) => (
                  <button key={c.value} type="button" aria-pressed={addCards === c.value} onClick={() => setAddCards(c.value)}>{c.label}</button>
                ))}
              </div>
            </div>
            <span className="summary-hint">{ADD_CARDS_CHOICES.find((c) => c.value === addCards)?.hint}</span>
          </fieldset>
        </div>

        <fieldset className="adm-rules" ref={listBox}>
          <legend>Shared cards</legend>
          <span className="summary-hint">{onCollections ? "Cards added to a shared collection later are shared too." : "For cards outside the shared collections."}</span>
          <div className="share-tools">
            <div className="adm-seg" role="group" aria-label="What to share">
              <button type="button" aria-pressed={onCollections} onClick={() => showTab("collections")}>Collections ({collections.length})</button>
              <button type="button" aria-pressed={!onCollections} onClick={() => showTab("cards")}>Single cards ({cards.length})</button>
            </div>
            <input
              type="search"
              className="adm-input"
              placeholder={searchLabel}
              aria-label={searchLabel}
              value={query}
              onChange={(e) => {
                setQuery(e.target.value);
                toListTop();
              }}
              // Enter would save and leave the page.
              onKeyDown={(e) => e.key === "Enter" && e.preventDefault()}
            />
          </div>
          {none ? (
            <Empty>{q ? "Nothing matches your search." : onCollections ? "No collections yet." : "No cards yet."}</Empty>
          ) : (
            <ul className="share-list">
              {onCollections
                ? shownCollections.map((c) => (
                    <li key={c.key}>
                      <label title={c.name}>
                        <input type="checkbox" checked={pickedKeys.has(c.key)} onChange={(e) => setCollections(withItem(collections, c.key, e.target.checked))} />
                        <span className="share-name">{c.name}</span>
                        <span className="share-count">{c.count}<span className="sr-only"> {c.count === 1 ? "card" : "cards"}</span></span>
                      </label>
                    </li>
                  ))
                : shownCards.map((b) => (
                    <li key={b.slug}>
                      <label title={b.author ? `${b.title}, ${b.author}` : b.title}>
                        <input type="checkbox" checked={pickedSlugs.has(b.slug)} onChange={(e) => setCards(withItem(cards, b.slug, e.target.checked))} />
                        <Cover url={b.thumb ?? undefined} />
                        <span className="share-name">{b.title}</span>
                      </label>
                    </li>
                  ))}
            </ul>
          )}
        </fieldset>

        <div className="cc-bar child-bar">
          {error && <p className="form-error" role="alert">{error}</p>}
          <div className="cc-bar-act">
            <button type="button" className="back-btn" disabled={busy} onClick={onClose}>Cancel</button>
            <button type="submit" className="primary-btn" disabled={busy}>Save changes</button>
          </div>
        </div>
      </form>
    </div>
  );
}
