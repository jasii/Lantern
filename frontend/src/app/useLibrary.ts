import { useCallback, useEffect, useMemo, useSyncExternalStore } from "react";
import { api } from "../lib/api";
import type { Card } from "../lib/types";
import { createLibrary } from "./libraryStore";

export { clearLibraryCache } from "./libraryStore";

export interface RefreshSummary {
  total: number;
  added: number;
  removed: number;
}

/** Stale-while-revalidate: paints the saved copy as soon as it is read, and asks the server at the same time. */
export function useLibrary(userId: string) {
  // One store per person, so another person's cards can never be on screen.
  const store = useMemo(() => createLibrary(userId), [userId]);
  const { cards, collectionCovers, collectionThumbCovers, ageShelves, loaded, loadError, restoring } = useSyncExternalStore(store.subscribe, store.getSnapshot);

  useEffect(() => {
    void store.load();
  }, [store]);

  /** Asks the server again after a failed first load. */
  const retry = useCallback(() => void store.load(), [store]);

  // The server looks for new and removed files on every library request, so fetching is enough.
  const refresh = useCallback(async (): Promise<RefreshSummary> => {
    const before = new Set(store.getSnapshot().cards.map((c) => c.slug));
    const fresh = await store.fetchCards();
    const kept = fresh.filter((c) => before.has(c.slug)).length;
    return { total: fresh.length, added: fresh.length - kept, removed: before.size - kept };
  }, [store]);

  const find = useCallback((slug: string) => store.getSnapshot().cards.find((c) => c.slug === slug), [store]);

  const patch = store.patch;

  const toggleUpNext = useCallback(
    async (card: Card) => {
      const inUpNext = !card.inUpNext;
      try {
        await api(`/api/library/${encodeURIComponent(card.slug)}/up-next`, { method: inUpNext ? "POST" : "DELETE" });
        patch(card.slug, () => ({ inUpNext }));
      } catch (err) {
        console.error(err);
      }
    },
    [patch],
  );

  const markFinished = useCallback(
    (slug: string) => {
      api(`/api/library/${encodeURIComponent(slug)}/mark-finished`, { method: "POST" })
        .then(() =>
          patch(slug, (c) => ({
            progress: { position_sec: 0, ...c.progress, is_finished: 1, track_num: c.tracks.length },
          })),
        )
        .catch(() => {});
    },
    [patch],
  );

  return { cards, collectionCovers, collectionThumbCovers, ageShelves, loaded, loadError, restoring, retry, find, refresh, toggleUpNext, markFinished };
}
