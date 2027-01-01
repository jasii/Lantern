import { useEffect, useState } from "react";
import { getJson } from "../lib/api";
import { isNetworkError, isOffline } from "../offline/reachability";
import type { Card, ManifestTab } from "../lib/types";

const TABS: [ManifestTab, string][] = [
  ["manifest", "manifest.json"],
  ["playlist", "playlist.json"],
  ["card", "card.txt"],
  ["tracks", "tracks.txt"],
];

interface Files {
  manifest?: { files?: Record<string, unknown> };
  raw?: Partial<Record<ManifestTab, string>>;
  /** Checksums of the audio are still being worked out. */
  hashing?: boolean;
}

/** While checksums are being worked out, look again this often (ms). */
const RECHECK = 15000;

/** The card's manifest and raw files. The library list leaves them out, so they are asked for here, and only once the
 * panel is opened. A copy of a card saved by an older version may still carry them. */
export function Manifest({ card }: { card: Card }) {
  const [tab, setTab] = useState<ManifestTab>("manifest");
  const own = !!card.raw && Object.keys(card.raw).length > 0;
  const [loaded, setLoaded] = useState<{ slug: string; files: Files } | null>(null);
  const [failed, setFailed] = useState("");
  const [loading, setLoading] = useState(false);
  const [open, setOpen] = useState(false);
  // A reply for another card (the page moved on while it was loading) is ignored.
  const files: Files = own ? card : loaded?.slug === card.slug ? loaded.files : {};
  const hashing = !own && !!files.hashing;

  useEffect(() => {
    setFailed("");
    setLoading(false);
    if (own || !open) return;
    let stale = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const load = () => {
      // Offline there is nothing to ask: stay quiet and show what there is.
      if (isOffline()) return;
      setLoading(true);
      getJson<Files>(`/api/cards/${encodeURIComponent(card.slug)}/files`).then(
        (got) => {
          if (stale) return;
          setLoaded({ slug: card.slug, files: got });
          setFailed("");
          setLoading(false);
          if (got.hashing) timer = setTimeout(load, RECHECK);
        },
        (err: unknown) => {
          if (stale) return;
          setLoading(false);
          if (!isNetworkError(err)) setFailed((err as Error).message);
        },
      );
    };
    load();
    return () => {
      stale = true;
      clearTimeout(timer);
    };
  }, [card.slug, own, open]);

  return (
    <section className="panel manifest-panel parent-only">
      <details onToggle={(e) => setOpen(e.currentTarget.open)}>
        <summary className="panel-header clickable">
          <h2>Archive Manifest &amp; Raw Files</h2>
          {files.manifest && <span className="summary-hint">{Object.keys(files.manifest.files || {}).length} files</span>}
        </summary>
        {loading && !files.raw && <p className="adm-sub" role="status">Loading the files…</p>}
        {failed && <p className="form-error" role="alert">Couldn't load the files: {failed}</p>}
        {hashing && <p className="adm-sub" role="status">Checksums are still being worked out.</p>}
        <div className="manifest-tabs">
          {TABS.map(([key, label]) => (
            <button key={key} type="button" className={`tab-btn${tab === key ? " active" : ""}`} onClick={() => setTab(key)}>
              {label}
            </button>
          ))}
        </div>
        <div className="manifest-content">{files.raw?.[tab]}</div>
      </details>
    </section>
  );
}
