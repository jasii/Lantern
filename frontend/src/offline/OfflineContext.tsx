import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import type { User } from "../lib/types";
import { scopeOf } from "./scope";
import { useIsOffline } from "./reachability";
import { cachesAvailable, listSaved, loadManifest, removeAll as removeAllSaved, removeCard, requestPersistence, saveCard, storageInfo, type SaveProgress, type StorageInfo } from "./saved";
import { syncOffline } from "./sync";
import { OfflineTracker } from "./tracker";
import { canSaveOffline } from "./rules";
import type { Manifest, SavedCard } from "./types";

/** One save in flight: bytes so far, or the reason it failed. */
export interface Saving {
  progress: SaveProgress;
  error?: string;
}

interface OfflineState {
  /** False in a browser that cannot keep files (no Cache Storage or IndexedDB). */
  supported: boolean;
  /** The server cannot be reached right now. */
  offline: boolean;
  tracker: OfflineTracker;
  saved: SavedCard[];
  /** Listening offline could not be written to this browser's storage (shown once). */
  listenNotice: boolean;
  dismissListenNotice: () => void;
  manifest: Manifest | null;
  saving: Record<string, Saving>;
  storage: StorageInfo | null;
  /** Whether "Save for offline" is offered for this card. */
  canSave: (slug: string) => boolean;
  isSaved: (slug: string) => boolean;
  save: (slug: string) => Promise<void>;
  cancel: (slug: string) => void;
  remove: (slug: string) => Promise<void>;
  removeAll: () => Promise<void>;
}

const Context = createContext<OfflineState | null>(null);

export function useOfflineState() {
  const state = useContext(Context);
  if (!state) throw new Error("useOfflineState needs an OfflineProvider");
  return state;
}

export function OfflineProvider({ user, children }: { user: User; children: (tracker: OfflineTracker) => ReactNode }) {
  const adult = user.role !== "kid";
  const offline = useIsOffline();
  const supported = cachesAvailable();
  // Saved books, the manifest and the listening record belong to the account in this household.
  const scope = scopeOf(user);
  const tracker = useMemo(() => new OfflineTracker(scope, adult), [scope, adult]);
  const [listenNotice, setListenNotice] = useState(false);
  useEffect(() => {
    tracker.onStorageError = () => setListenNotice(true);
    return () => {
      tracker.onStorageError = undefined;
    };
  }, [tracker]);
  const [saved, setSaved] = useState<SavedCard[]>([]);
  const [manifest, setManifest] = useState<Manifest | null>(null);
  const [saving, setSaving] = useState<Record<string, Saving>>({});
  const [storage, setStorage] = useState<StorageInfo | null>(null);
  const aborts = useRef(new Map<string, AbortController>());

  const reload = useCallback(async () => {
    if (!supported) return;
    setSaved(await listSaved(scope).catch(() => []));
    setStorage(await storageInfo().catch(() => null));
  }, [supported, scope]);

  // Everything this device already knows: saved books, the last manifest and listening not yet sent.
  useEffect(() => {
    let live = true;
    (async () => {
      if (!supported) return;
      await tracker.load().catch(() => {});
      const m = await loadManifest(scope).catch(() => null);
      if (!live) return;
      tracker.setManifest(m);
      setManifest(m);
      await reload();
    })();
    return () => {
      live = false;
    };
  }, [tracker, supported, scope, reload]);

  // Back online (and on first load): send what was listened to offline and refresh the rules and the saved books.
  useEffect(() => {
    if (offline || !supported) return;
    let live = true;
    syncOffline(
      tracker,
      (slug, bytes, total) => live && setSaving((s) => ({ ...s, [slug]: { progress: { bytes, total } } })),
      () => [...aborts.current.keys()],
    )
      .then((fresh) => {
        if (!live) return;
        if (fresh) setManifest(fresh);
        setSaving({});
        return reload();
      })
      .catch(() => {});
    return () => {
      live = false;
    };
  }, [offline, supported, tracker, reload]);

  // Leaving the page closes the chunk being listened to, so it is kept for the next sync.
  useEffect(() => {
    const leave = () => tracker.flush();
    window.addEventListener("pagehide", leave);
    return () => {
      window.removeEventListener("pagehide", leave);
      tracker.flush();
    };
  }, [tracker]);

  const slugs = useMemo(() => (manifest ? new Set(manifest.cards.map((c) => c.slug)) : null), [manifest]);
  const canSave = useCallback(
    (slug: string) => supported && !offline && canSaveOffline(adult, manifest?.offline.mode, slugs, slug, manifest?.rules),
    [supported, offline, adult, manifest, slugs],
  );
  const isSaved = useCallback((slug: string) => saved.some((s) => s.slug === slug), [saved]);

  const save = useCallback(
    async (slug: string) => {
      if (aborts.current.has(slug)) return;
      const abort = new AbortController();
      aborts.current.set(slug, abort);
      setSaving((s) => ({ ...s, [slug]: { progress: { bytes: 0, total: 0 } } }));
      void requestPersistence();
      try {
        await saveCard(scope, slug, (progress) => setSaving((s) => ({ ...s, [slug]: { progress } })), abort.signal);
        setSaving((s) => {
          const { [slug]: _done, ...rest } = s;
          return rest;
        });
      } catch (err) {
        if (abort.signal.aborted) {
          setSaving((s) => {
            const { [slug]: _gone, ...rest } = s;
            return rest;
          });
        } else {
          const quota = err instanceof DOMException && err.name === "QuotaExceededError";
          setSaving((s) => ({
            ...s,
            [slug]: { progress: s[slug]?.progress ?? { bytes: 0, total: 0 }, error: quota ? "Not enough space on this device." : err instanceof Error ? err.message : "Could not save. Try again." },
          }));
        }
      } finally {
        aborts.current.delete(slug);
        await reload();
      }
    },
    [scope, reload],
  );

  const dismissListenNotice = useCallback(() => setListenNotice(false), []);
  const cancel = useCallback((slug: string) => aborts.current.get(slug)?.abort(), []);

  const remove = useCallback(
    async (slug: string) => {
      await removeCard(scope, slug);
      await reload();
    },
    [scope, reload],
  );

  const removeAll = useCallback(async () => {
    await removeAllSaved(scope);
    await reload();
  }, [scope, reload]);

  const value = useMemo<OfflineState>(
    () => ({ supported, offline, tracker, saved, listenNotice, dismissListenNotice, manifest, saving, storage, canSave, isSaved, save, cancel, remove, removeAll }),
    [supported, offline, tracker, saved, listenNotice, dismissListenNotice, manifest, saving, storage, canSave, isSaved, save, cancel, remove, removeAll],
  );
  return <Context.Provider value={value}>{children(tracker)}</Context.Provider>;
}
