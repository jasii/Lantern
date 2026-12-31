import { useEffect, useRef, useState } from "react";
import { AiArtMaker } from "./AiArtMaker";
import { artProblem, IMAGE_ACCEPT } from "../lib/artApi";
import type { ArtPreview } from "../lib/artApi";
import { DEFAULT_ICON } from "../lib/cards";

interface Props {
  /** What names this art in labels, e.g. "card" or "collection". */
  what: string;
  coverUrl?: string | null;
  /** Whether "Use automatic art" has anything to undo. */
  canReset?: boolean;
  upload: (file: File) => Promise<void>;
  reset: () => Promise<void>;
  /** Make a picture with AI; shown only to the server admin. */
  ai?: { generate: (extra: string) => Promise<ArtPreview>; apply: (previewId: string) => Promise<void> };
}

/** A picture with Change art (choose, preview, upload) and Use automatic art. */
export function ArtControls({ what, coverUrl, canReset = true, upload, reset, ai }: Props) {
  const input = useRef<HTMLInputElement>(null);
  const [file, setFile] = useState<File | null>(null);
  const [preview, setPreview] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [aiOpen, setAiOpen] = useState(false);

  useEffect(() => {
    if (!file) return setPreview("");
    const url = URL.createObjectURL(file);
    setPreview(url);
    return () => URL.revokeObjectURL(url);
  }, [file]);

  const choose = (picked: File | undefined) => {
    if (!picked) return;
    const problem = artProblem(picked);
    setError(problem);
    setFile(problem ? null : picked);
  };

  const run = async (work: () => Promise<void>) => {
    setBusy(true);
    setError("");
    try {
      await work();
      setFile(null);
      if (input.current) input.current.value = "";
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="art-controls" aria-busy={busy}>
      <img className="art-preview" src={preview || coverUrl || DEFAULT_ICON} alt={file ? `New ${what} art, not saved yet` : `Current ${what} art`} />
      <div className="art-controls-side">
        <input ref={input} type="file" accept={IMAGE_ACCEPT} hidden tabIndex={-1} aria-label={`Choose ${what} art`} onChange={(e) => choose(e.target.files?.[0])} />
        <div className="art-actions">
          {file ? (
            <>
              <button type="button" className="card-open-btn" disabled={busy} onClick={() => void run(() => upload(file))}>{busy ? "Saving…" : "Save art"}</button>
              <button type="button" className="back-btn" disabled={busy} onClick={() => (setFile(null), setError(""))}>Cancel</button>
            </>
          ) : (
            <>
              {!aiOpen && <button type="button" className="back-btn" disabled={busy} onClick={() => input.current?.click()}>Change art</button>}
              {!aiOpen && canReset && <button type="button" className="back-btn" disabled={busy} onClick={() => void run(reset)}>Use automatic art</button>}
              {ai && <AiArtMaker what={what} generate={ai.generate} apply={ai.apply} onOpenChange={setAiOpen} />}
            </>
          )}
        </div>
        <p className="art-hint">PNG, JPEG or WebP, up to 10 MB.</p>
        {error && <p className="form-error" role="alert">{error}</p>}
      </div>
    </div>
  );
}
