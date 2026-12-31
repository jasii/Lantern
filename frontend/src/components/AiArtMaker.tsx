import { useEffect, useRef, useState } from "react";
import type { ArtPreview } from "../lib/artApi";
import { createRunGuard } from "../lib/runGuard";
import { AiButton } from "./Ai";

interface ViewProps {
  what: string;
  /** Null while nothing has been made yet. */
  preview: ArtPreview | null;
  working: boolean;
  /** Saving the chosen picture: it can no longer be cancelled. */
  applying?: boolean;
  extra: string;
  error: string;
  onExtra: (text: string) => void;
  onGenerate: () => void;
  onUse: () => void;
  onCancel: () => void;
}

/** The picture-making panel: progress, the new picture, and its buttons. */
export function AiArtView({ what, preview, working, applying = false, extra, error, onExtra, onGenerate, onUse, onCancel }: ViewProps) {
  return (
    <div className="ai-art" aria-busy={working}>
      {working && (
        <p className="art-hint" role="status">Making a picture. This can take a few minutes.</p>
      )}
      {preview && !working && <img className="ai-art-img" src={preview.url} alt={`New ${what} art, not saved yet`} />}
      <label className="ai-art-extra">
        <span>{preview ? "Change something? (optional)" : "Anything to add? (optional)"}</span>
        <input type="text" className="adm-input" maxLength={500} placeholder="For example, a red scarf" value={extra} disabled={working} onChange={(e) => onExtra(e.target.value)} />
      </label>
      <div className="art-actions">
        {preview && !working && <button type="button" className="card-open-btn" onClick={onUse}>Use this picture</button>}
        <button type="button" className="back-btn" disabled={working} onClick={onGenerate}>{preview ? "Try again" : "Make picture"}</button>
        <button type="button" className="back-btn" disabled={applying} onClick={onCancel}>Cancel</button>
      </div>
      {error && <p className="form-error" role="alert">{error}</p>}
    </div>
  );
}

interface Props {
  what: string;
  generate: (extra: string) => Promise<ArtPreview>;
  apply: (previewId: string) => Promise<void>;
  /** Told when the panel opens or closes. */
  onOpenChange?: (open: boolean) => void;
  /** Starts with the panel open, for a caller with its own button. */
  opened?: boolean;
}

/** "Make a picture with AI": only for the server admin, and grayed out until pictures are set up. */
export function AiArtMaker({ what, generate, apply, onOpenChange, opened = false }: Props) {
  const [open, setOpenState] = useState(opened);
  const [applying, setApplying] = useState(false);
  const [working, setWorking] = useState(false);
  const [preview, setPreview] = useState<ArtPreview | null>(null);
  const [extra, setExtra] = useState("");
  const [error, setError] = useState("");
  const guard = useRef(createRunGuard()).current;
  const setOpen = (value: boolean) => {
    setOpenState(value);
    onOpenChange?.(value);
  };

  useEffect(() => () => guard.cancel(), [guard]);

  const close = () => {
    guard.cancel();
    setOpen(false);
    setWorking(false);
    setApplying(false);
    setPreview(null);
    setExtra("");
    setError("");
  };

  const make = async () => {
    const mine = guard.start();
    setWorking(true);
    setError("");
    try {
      const made = await generate(extra);
      if (guard.isCurrent(mine)) setPreview(made);
    } catch (err) {
      if (guard.isCurrent(mine)) setError((err as Error).message);
    } finally {
      if (guard.isCurrent(mine)) setWorking(false);
    }
  };

  const use = async () => {
    if (!preview) return;
    const mine = guard.start();
    setWorking(true);
    setApplying(true);
    setError("");
    try {
      await apply(preview.previewId);
      if (guard.isCurrent(mine)) close();
    } catch (err) {
      if (guard.isCurrent(mine)) {
        setError((err as Error).message);
        setWorking(false);
        setApplying(false);
      }
    }
  };

  if (!open) {
    return <AiButton feature="pictures" onClick={() => setOpen(true)}>Make a picture with AI</AiButton>;
  }
  return (
    <AiArtView what={what} preview={preview} working={working} applying={applying} extra={extra} error={error} onExtra={setExtra} onGenerate={() => void make()} onUse={() => void use()} onCancel={close} />
  );
}
