import { useEffect, useRef, useState } from "react";
import { artProblem } from "../lib/artApi";
import {
  addPage,
  debounce,
  emptyResults,
  fetchIcons,
  hasMore,
  iconLabel,
  SEARCH_DELAY_MS,
  type IconPage,
  type IconResults,
  type LibraryIcon,
} from "../lib/iconPicker";

export type IconChoice = { kind: "library"; icon: LibraryIcon } | { kind: "upload"; file: File } | { kind: "none" };

interface Props {
  trackTitle: string;
  /** Whether a chosen icon can be removed. False while the track shows its default number icon. */
  canRemove?: boolean;
  /** Removing gives back the card's own icon, not none, so the button says that. */
  restoresOriginal?: boolean;
  /** Applies the choice; rejects with a message to show. The dialog closes when it resolves. */
  onChoose: (choice: IconChoice) => Promise<void>;
  onClose: () => void;
}

/** The icon library as searched so far: what is typed, the pages loaded and how to get more. */
export function useIconLibrary(fetchPage: (query: string, page: number) => Promise<IconPage> = fetchIcons) {
  const [typed, setTyped] = useState("");
  // One request at a time: a new search is page 1, "Load more" is the next page, `retry` asks again.
  const [req, setReq] = useState({ query: "", page: 1, retry: 0 });
  const [results, setResults] = useState<IconResults>(emptyResults);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const latest = useRef(0);
  const setQueryLater = useRef(debounce((q: string) => setReq((r) => ({ query: q, page: 1, retry: r.retry })), SEARCH_DELAY_MS)).current;

  useEffect(() => setQueryLater.cancel, [setQueryLater]);

  useEffect(() => {
    const ticket = ++latest.current;
    setLoading(true);
    setError("");
    fetchPage(req.query, req.page)
      .then((data) => {
        if (ticket !== latest.current) return;
        setResults((prev) => addPage(prev, req.page, data));
      })
      .catch((err: Error) => ticket === latest.current && setError(err.message))
      .finally(() => ticket === latest.current && setLoading(false));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [req]);

  return {
    typed,
    type: (text: string) => {
      setTyped(text);
      setQueryLater(text);
    },
    results,
    loading,
    error,
    retry: () => setReq((r) => ({ ...r, retry: r.retry + 1 })),
    more: () => setReq((r) => ({ ...r, page: results.page + 1 })),
  };
}

/** The search box and the grid of the icon library. `problem` is something else that went wrong, said in the same place. */
export function IconLibrary({ library, busy, problem = "", onPick }: { library: ReturnType<typeof useIconLibrary>; busy: boolean; problem?: string; onPick: (icon: LibraryIcon) => void }) {
  const { results, loading } = library;
  const error = problem || library.error;
  return (
    <>
      <input
        type="search"
        className="adm-input icon-search"
        placeholder="Search icons"
        aria-label="Search icons"
        value={library.typed}
        // The picker sits inside the edit form in the page; Enter must not save that form.
        onKeyDown={(e) => e.key === "Enter" && e.preventDefault()}
        onChange={(e) => library.type(e.target.value)}
      />
      <div className="icon-grid" role="group" aria-label="Icons" aria-busy={loading}>
        {results.items.map((icon) => {
          const label = iconLabel(icon);
          return (
            <button key={icon.id} type="button" className="icon-cell" title={label} aria-label={label} disabled={busy} onClick={() => onPick(icon)}>
              <img src={icon.url} alt="" width={32} height={32} loading="lazy" />
            </button>
          );
        })}
      </div>
      <p className="summary-hint" role="status">
        {loading ? "Loading…" : results.items.length ? `${results.items.length} of ${results.total} icons` : error ? "" : "No icons found."}
      </p>
      {error && (
        <p className="form-error" role="alert">
          {error}
          {!results.items.length && <> <button type="button" className="adm-link" onClick={library.retry}>Try again</button></>}
        </p>
      )}
    </>
  );
}

/** A dialog to pick a track's icon from the icon library, upload a PNG, or remove the icon. */
export function IconPicker({ trackTitle, canRemove = true, restoresOriginal = false, onChoose, onClose }: Props) {
  const dialog = useRef<HTMLDialogElement>(null);
  const file = useRef<HTMLInputElement>(null);
  const library = useIconLibrary();
  const { results, loading } = library;
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  useEffect(() => dialog.current?.showModal(), []);

  const choose = async (choice: IconChoice) => {
    setBusy(true);
    setError("");
    try {
      await onChoose(choice);
      dialog.current?.close();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  const upload = (picked: File | undefined) => {
    if (!picked) return;
    if (picked.type !== "image/png") return setError("Choose a PNG picture.");
    const problem = artProblem(picked);
    if (problem) return setError(problem);
    void choose({ kind: "upload", file: picked });
  };

  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog icon-picker"
      aria-labelledby="icon-picker-title"
      // React bubbles these to an enclosing dialog, which would close with it and lose what was typed there.
      onClose={(e) => {
        e.stopPropagation();
        onClose();
      }}
      onCancel={(e) => e.stopPropagation()}
      onClick={(e) => e.target === dialog.current && dialog.current?.close()}
    >
      <h2 id="icon-picker-title">Choose an icon for {trackTitle}</h2>
      <IconLibrary library={library} busy={busy} problem={error} onPick={(icon) => void choose({ kind: "library", icon })} />
      <div className="info-actions">
        {hasMore(results) && (
          <button type="button" className="back-btn" disabled={loading || busy} onClick={library.more}>Load more</button>
        )}
        <input ref={file} type="file" accept="image/png" hidden tabIndex={-1} aria-label="Upload your own icon" onChange={(e) => upload(e.target.files?.[0])} />
        <button type="button" className="back-btn" disabled={busy} onClick={() => file.current?.click()}>Upload your own</button>
        {canRemove && <button type="button" className="back-btn" disabled={busy} onClick={() => void choose({ kind: "none" })}>{restoresOriginal ? "Use the original icon" : "No icon"}</button>}
        <button type="button" className="back-btn" disabled={busy} onClick={() => dialog.current?.close()}>Cancel</button>
      </div>
    </dialog>
  );
}
