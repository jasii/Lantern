import { useCallback, useEffect, useRef, useState } from "react";
import { api, httpErrorMessage } from "../lib/api";
import { durationText, trackCount } from "../lib/cardsCreate";
import { ConfirmDialog } from "./bits";
import { Icon } from "./rows";
import { deleteDraft, DRAFTS } from "./draftApi";

interface Draft {
  draftId: string;
  createdAt: number;
  updatedAt: number;
  tracks: number;
  seconds: number;
  title: string;
}

/** Cards started from audio and not made yet: continue one or throw it away. */
export function UnfinishedCards({ active, revision, elsewhere = "", onContinue, onDiscarded }: { active: boolean; revision: number; /** Draft ids already offered above this list. */ elsewhere?: string; onContinue: (draftId: string) => void; onDiscarded: (draftId: string) => void }) {
  const [all, setDrafts] = useState<Draft[]>([]);
  const [problem, setProblem] = useState("");
  const [asking, setAsking] = useState<Draft | null>(null);
  const [busy, setBusy] = useState(false);
  const title = useRef<HTMLHeadingElement>(null);

  const load = useCallback(async () => {
    try {
      const res = await api(DRAFTS);
      if (res.status === 404 || res.status === 405) return; // an older server
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(httpErrorMessage(res.status, data));
      setDrafts((data as { drafts: Draft[] }).drafts);
    } catch (err) {
      setProblem((err as Error).message);
    }
  }, []);

  useEffect(() => {
    if (!active) return;
    setProblem("");
    void load();
  }, [active, revision, load]);

  const discard = async (draft: Draft) => {
    setBusy(true);
    setProblem("");
    try {
      await deleteDraft(draft.draftId);
      onDiscarded(draft.draftId);
    } catch (err) {
      setProblem((err as Error).message);
    }
    await load();
    setBusy(false);
    setAsking(null);
    title.current?.focus({ preventScroll: true });
  };

  const above = new Set(elsewhere.split(" "));
  const drafts = all.filter((d) => !above.has(d.draftId));
  if (!drafts.length && !problem) return null;
  const name = (d: Draft) => d.title.trim() || "Untitled card";

  return (
    <section className="cc-group" aria-labelledby="cc-drafts-title">
      <h2 id="cc-drafts-title" className="cc-group-title" ref={title} tabIndex={-1}>Unfinished cards</h2>
      {problem && <p className="form-error" role="alert">{problem}</p>}
      {drafts.length > 0 && (
        <ul className="cc-box">
          {drafts.map((d) => (
            <li key={d.draftId} className="cc-row-split">
              <button type="button" className="cc-row" onClick={() => onContinue(d.draftId)}>
                <span className="cc-row-text">
                  <span className="cc-row-title">{name(d)}</span>
                  <span className="cc-hint">{`${trackCount(d.tracks)}, ${durationText(d.seconds)}`}</span>
                </span>
              </button>
              <button type="button" className="cc-row-act" aria-label={`Discard ${name(d)}`} onClick={() => setAsking(d)}>
                <Icon name="trash" />
              </button>
            </li>
          ))}
        </ul>
      )}
      {asking && (
        <ConfirmDialog title={`Discard ${name(asking)}?`} confirm="Discard" cancel="Keep it" busy={busy} onConfirm={() => void discard(asking)} onCancel={() => setAsking(null)}>
          The audio you added is removed from the server.
        </ConfirmDialog>
      )}
    </section>
  );
}
