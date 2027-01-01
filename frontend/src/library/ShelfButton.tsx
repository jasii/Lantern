import { createContext, useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import { Avatar } from "../components/Avatar";
import { CheckIcon, CloseIcon, ShelfIcon } from "../components/Icons";
import { titleOf } from "../lib/cards";
import { createShelfStore, shelfAction, type ShelfChild, type ShelfStore } from "../lib/curatedShelves";
import type { Card } from "../lib/types";

/** Null when the person looking is not a grown-up: then no book has a shelf button. */
export const ShelfContext = createContext<ShelfStore | null>(null);

/**
 * The curated shelves for one library view. Read when the view is shown and when the tab comes back, so a rule
 * changed on the Family page (or elsewhere) is picked up. Never waited for: the books are drawn without it.
 */
export function useCuratedShelves(enabled: boolean, shown: boolean): ShelfStore | null {
  const store = useMemo(() => (enabled ? createShelfStore() : null), [enabled]);
  useEffect(() => {
    if (!store || !shown) return;
    const load = () => {
      if (document.visibilityState !== "hidden") void store.load();
    };
    void store.load();
    window.addEventListener("focus", load);
    document.addEventListener("visibilitychange", load);
    return () => {
      window.removeEventListener("focus", load);
      document.removeEventListener("visibilitychange", load);
    };
  }, [store, shown]);
  return store;
}

const none = () => () => {};

/** The last change, said aloud. A modal dialog hides what is outside it, so each dialog carries its own. */
export function ShelfToast() {
  const store = useContext(ShelfContext);
  const notice = useSyncExternalStore(store?.subscribe ?? none, () => store?.notice() ?? null, () => null);
  if (!store) return null;
  return (
    <div className="recap-toast shelf-toast" role={notice?.error ? "alert" : "status"}>
      {notice?.text}
    </div>
  );
}

/** Puts a book on a child's hand-picked shelf: an icon on a tile, or a text button in the card details. */
export function ShelfButton({ card, text = false }: { card: Card; text?: boolean }) {
  const store = useContext(ShelfContext);
  const snapshot = () => store?.snapshot(card.slug) ?? "[]";
  const state = useSyncExternalStore(store?.subscribe ?? none, snapshot, snapshot);
  const children = useMemo(() => JSON.parse(state) as ShelfChild[], [state]);
  const [picking, setPicking] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const action = shelfAction(children);
  if (!store || !action) return null;
  const toggle = (childId: string) => void store.toggle(childId, card.slug, titleOf(card));

  return (
    <>
      <button
        ref={trigger}
        type="button"
        className={text ? "back-btn" : `card-shelf-btn${action.on ? " active" : ""}`}
        title={text ? undefined : action.label}
        aria-label={text ? undefined : action.label}
        aria-haspopup={action.direct ? undefined : "dialog"}
        onClick={() => (action.direct ? toggle(action.direct) : setPicking(true))}
      >
        {text ? action.label : <ShelfIcon filled={action.on} />}
      </button>
      {picking && !action.direct && (
        <ShelfPicker
          title={titleOf(card)}
          slug={card.slug}
          children={children}
          onToggle={toggle}
          onClose={() => {
            setPicking(false);
            // Safari does not focus a button on click, so hand focus back by hand.
            trigger.current?.focus();
          }}
        />
      )}
    </>
  );
}

/** Which children have this book: choosing one puts it on their shelf or takes it off. */
export function ShelfPicker({ title, slug, children, onToggle, onClose }: { title: string; slug: string; children: ShelfChild[]; onToggle: (childId: string) => void; onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => dialog.current?.showModal(), []);

  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog shelf-picker"
      aria-labelledby={`shelf-title-${slug}`}
      // Inside the card details, closing this must not close those too.
      onClose={(e) => {
        e.stopPropagation();
        onClose();
      }}
      onCancel={(e) => e.stopPropagation()}
      onClick={(e) => {
        e.stopPropagation();
        if (e.target === dialog.current) dialog.current?.close();
      }}
    >
      <button type="button" className="info-close" aria-label="Close" onClick={() => dialog.current?.close()}>
        <CloseIcon />
      </button>
      <h2 id={`shelf-title-${slug}`}>Add to a child's shelf</h2>
      <p className="shelf-picker-book">{title}</p>
      <ul className="shelf-picker-list">
        {children.map((child) => (
          <li key={child.id}>
            <button type="button" className="user-menu-item" aria-pressed={child.on} onClick={() => onToggle(child.id)}>
              <Avatar who={child} size="sm" />
              <span>{child.username}</span>
              <span className="shelf-picker-check">{child.on && <CheckIcon />}</span>
            </button>
          </li>
        ))}
      </ul>
      <ShelfToast />
    </dialog>
  );
}
