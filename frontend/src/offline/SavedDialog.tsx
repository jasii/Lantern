import { useEffect, useRef } from "react";
import { formatBytes } from "../lib/format";
import { useOfflineState } from "./OfflineContext";

/** The books saved in this browser, with their size, a way to remove them, and how much space is used. */
export function SavedDialog({ onClose }: { onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const { saved, storage, remove, removeAll, offline } = useOfflineState();
  useEffect(() => dialog.current?.showModal(), []);
  const total = saved.reduce((sum, s) => sum + s.bytes, 0);

  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog"
      aria-labelledby="saved-title"
      onClose={onClose}
      onClick={(e) => e.target === dialog.current && dialog.current?.close()}
    >
      <h2 id="saved-title">Saved for offline</h2>
      {saved.length === 0 ? (
        <p className="summary-hint">Nothing saved on this device yet. Open a book and choose "Save for offline".</p>
      ) : (
        <ul className="saved-list">
          {saved.map((s) => (
            <li key={s.slug}>
              <span className="saved-title">{s.card.title}</span>
              <span className="summary-hint">{formatBytes(s.bytes)}</span>
              <button type="button" className="back-btn" aria-label={`Remove ${s.card.title}`} onClick={() => remove(s.slug)}>Remove</button>
            </li>
          ))}
        </ul>
      )}
      {saved.length > 0 && <p className="summary-hint">{saved.length} saved, {formatBytes(total)}</p>}
      {storage && storage.quota > 0 && (
        <p className="summary-hint">
          This browser is using {formatBytes(storage.usage)} of about {formatBytes(storage.quota)}.{" "}
          {storage.persisted ? "Saved books are protected from automatic clean-up." : "The browser may clear saved books when it runs low on space."}
        </p>
      )}
      <p className="summary-hint">Saved books stay on this browser for this account only. For listening away from home, the Android app is the dependable choice.</p>
      {offline && <p className="summary-hint">You are offline.</p>}
      <div className="modal-actions">
        {saved.length > 0 && <button type="button" className="danger-btn" onClick={removeAll}>Remove all</button>}
        <button type="button" className="back-btn" onClick={() => dialog.current?.close()}>Close</button>
      </div>
    </dialog>
  );
}
