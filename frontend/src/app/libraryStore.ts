/*
 * One person's library: the server's last answer, the copy of it kept in IndexedDB for a fast first paint, and
 * what is on screen (that answer plus local changes). Plain code; `useLibrary` connects it to React.
 */
import { api, httpErrorMessage } from "../lib/api";
import { parseLibrary, type LibraryResponse } from "../lib/libraryResponse";
import type { Card } from "../lib/types";
import { idbDelete, idbGet, idbPut } from "../offline/idb";

/** How long the first request waits for the saved copy, so it can send that copy's ETag. */
const ETAG_WAIT_MS = 300;
/** How long a failed request waits for the saved copy before saying there is nothing to show. */
const RESTORE_WAIT_MS = 3000;

const OLD_PREFIX = "lantern_library_";
export const savedLibraryKey = (userId: string) => `library/${userId}`;

interface Answer {
  data: LibraryResponse;
  /** Null when the server sent none. */
  etag: string | null;
}

export interface LibrarySnapshot extends LibraryResponse {
  loaded: boolean; // true once the server has answered (or failed to)
  loadError: string;
  restoring: boolean; // true while the saved copy may still be on its way
}

// Counts sign-outs per person, so work started before one cannot save or show their library again.
const forgotten = new Map<string, number>();
const forgottenCount = (userId: string) => forgotten.get(userId) ?? 0;

/** Forgets the copy of a person's library kept for a fast first paint (on sign-out). */
export function clearLibraryCache(userId: string) {
  forgotten.set(userId, forgottenCount(userId) + 1);
  idbDelete("meta", savedLibraryKey(userId)).catch(() => {});
  removeOldCopies();
}

/** The copy used to live in localStorage, where it filled most of the quota. */
function removeOldCopies() {
  try {
    const keys = Array.from({ length: localStorage.length }, (_, i) => localStorage.key(i));
    for (const key of keys) if (key?.startsWith(OLD_PREFIX)) localStorage.removeItem(key);
  } catch {
    // no storage, nothing to clear
  }
}

async function readSaved(userId: string): Promise<Answer | null> {
  try {
    const saved = await idbGet<{ data?: unknown; etag?: unknown }>("meta", savedLibraryKey(userId));
    if (!saved) return null;
    return { data: parseLibrary(saved.data), etag: typeof saved.etag === "string" ? saved.etag : null };
  } catch {
    return null;
  }
}

const after = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

export function createLibrary(userId: string) {
  const epoch = forgottenCount(userId);
  const current = () => forgottenCount(userId) === epoch;
  let snapshot: LibrarySnapshot = { ...parseLibrary(null), loaded: false, loadError: "", restoring: true };
  const listeners = new Set<() => void>();
  let answer: Answer | null = null; // what the server last said, without local changes
  let sent = 0;
  let applied = 0;
  let restored: Promise<void> | null = null;
  let soon: Promise<unknown>;

  const set = (change: Partial<LibrarySnapshot>) => {
    if ((Object.keys(change) as (keyof LibrarySnapshot)[]).every((key) => snapshot[key] === change[key])) return;
    snapshot = { ...snapshot, ...change };
    listeners.forEach((listener) => listener());
  };

  /** Starts reading the saved copy, once. */
  const restore = () => {
    if (restored) return restored;
    removeOldCopies();
    const painted = readSaved(userId).then((saved) => {
      // A server answer that got here first is newer than the copy.
      if (!saved || answer || !current()) return;
      answer = saved;
      set(saved.data);
    });
    restored = Promise.race([painted, after(RESTORE_WAIT_MS)]).then(() => set({ restoring: false }));
    soon = Promise.race([restored, after(ETAG_WAIT_MS)]);
    return restored;
  };

  /** Asks the server and shows what it says. */
  const fetchCards = async (): Promise<Card[]> => {
    restore();
    await soon;
    const held = answer;
    const seq = ++sent;
    const res = await api("/api/library", held?.etag ? { headers: { "If-None-Match": held.etag } } : {});
    let next: Answer;
    if (res.status === 304 && held?.etag) {
      next = held;
    } else {
      if (!res.ok) throw new Error(httpErrorMessage(res.status));
      next = { data: parseLibrary(await res.json()), etag: res.headers.get("ETag") };
    }
    // A slow reply to an earlier request must not undo a later one.
    if (seq < applied && answer) return answer.data.cards;
    applied = seq;
    const changed = !answer || (next.etag ? next.etag !== answer.etag : JSON.stringify(next.data) !== JSON.stringify(answer.data));
    if (changed) {
      answer = next;
      if (current()) {
        const key = savedLibraryKey(userId);
        // If it can't be saved, an older copy must not stay behind.
        idbPut("meta", key, next).catch(() => idbDelete("meta", key).catch(() => {}));
      }
    }
    // Local changes are dropped: the screen goes back to what the server said.
    set(answer!.data);
    return answer!.data.cards;
  };

  return {
    subscribe(listener: () => void) {
      listeners.add(listener);
      return () => void listeners.delete(listener);
    },
    getSnapshot: () => snapshot,
    fetchCards,
    /** The first load, and another go after it failed. */
    async load() {
      set({ loadError: "" });
      try {
        await fetchCards();
        set({ loaded: true, restoring: false });
      } catch (err) {
        await restore(); // so "nothing to show" is not said while the saved books are still being read
        set({ loadError: (err as Error).message, loaded: true }); // keep showing the books we have
      }
    },
    /** A change made here, on top of the server's answer until it answers again. */
    patch(slug: string, change: (card: Card) => Partial<Card>) {
      set({ cards: snapshot.cards.map((c) => (c.slug === slug ? { ...c, ...change(c) } : c)) });
    },
  };
}
