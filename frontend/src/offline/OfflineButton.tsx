import { OfflineIcon } from "../components/Icons";
import { formatBytes } from "../lib/format";
import { useOfflineState } from "./OfflineContext";

/** "Save for offline" on a card: the progress while it downloads, then "Saved" with a way to remove it.
 * `row` is the full-width line on the card's page: an icon, the label, and what a tap does at the far end. */
export function OfflineButton({ slug, row = false }: { slug: string; row?: boolean }) {
  const { supported, canSave, isSaved, saving, save, cancel, remove } = useOfflineState();
  if (!supported) return null;
  const active = saving[slug];
  // Announced when a save finishes or fails; the region is always there so the change is read out.
  const announce = isSaved(slug) ? "Saved for offline." : active?.error ?? "";
  const className = row ? "file-row" : "back-btn";
  const status = <span className="sr-only" role="status" aria-live="polite">{announce}</span>;
  if (active && !active.error) {
    const { bytes, total } = active.progress;
    const percent = total > 0 ? ` ${Math.min(99, Math.floor((bytes / total) * 100))}%` : bytes > 0 ? ` ${formatBytes(bytes)}` : "";
    const now = total > 0 ? Math.min(99, Math.floor((bytes / total) * 100)) : undefined;
    return (
      <>
        {status}
        <span
          className={row ? "sr-only" : "summary-hint"}
          role="progressbar"
          aria-label="Saving for offline"
          aria-valuemin={0}
          aria-valuemax={100}
          aria-valuenow={now}
          aria-valuetext={now === undefined ? `${formatBytes(bytes)} saved` : `${now}%`}
        >
          {percent.trim() || "Saving…"}
        </span>
        <button type="button" className={className} onClick={() => cancel(slug)} aria-label={`Cancel saving for offline${now === undefined ? "" : `, ${now}% done`}`}>
          {row ? <><OfflineIcon /><span>Saving{percent || "…"}</span><span className="summary-hint">Cancel</span></> : <>Saving{percent} · Cancel</>}
        </button>
      </>
    );
  }
  if (isSaved(slug)) {
    return (
      <>
        {status}
        <button type="button" className={className} onClick={() => remove(slug)} aria-label="Remove from offline storage">
          {row ? <><OfflineIcon saved /><span>Saved for offline</span><span className="summary-hint">Remove</span></> : "Saved for offline · Remove"}
        </button>
      </>
    );
  }
  if (!canSave(slug)) return null;
  return (
    <>
      {status}
      <button type="button" className={className} onClick={() => save(slug)}>
        {row && <OfflineIcon />}
        <span>{active?.error ? "Try saving again" : "Save for offline"}</span>
      </button>
      {active?.error && <span className="summary-hint">{active.error}</span>}
    </>
  );
}
