import { useCallback, useEffect, useRef, useState } from "react";
import { ago } from "../admin/format";
import { api, httpErrorMessage } from "../lib/api";
import { FAMILY_SUBMISSIONS_URL, statusText, submissionTitle, type Submission } from "../lib/submissions";
import { ConfirmDialog } from "./bits";
import { useCards } from "./context";

/** A parent's "Cards you sent": where each one stands, and Withdraw while it waits. */
export function SentCards({ active, revision }: { active: boolean; revision: number }) {
  const { openCard } = useCards();
  const [list, setList] = useState<Submission[]>([]);
  const [problem, setProblem] = useState("");
  const [asking, setAsking] = useState<Submission | null>(null);
  const [busy, setBusy] = useState(false);
  const title = useRef<HTMLHeadingElement>(null);

  const load = useCallback(async () => {
    try {
      const res = await api(FAMILY_SUBMISSIONS_URL);
      if (res.status === 404 || res.status === 405) return; // an older server
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(httpErrorMessage(res.status, data));
      setList((data as { submissions: Submission[] }).submissions);
    } catch (err) {
      setProblem((err as Error).message);
    }
  }, []);

  useEffect(() => {
    if (!active) return;
    setProblem("");
    void load();
  }, [active, revision, load]);

  const withdraw = async (item: Submission) => {
    setBusy(true);
    setProblem("");
    try {
      const res = await api(`${FAMILY_SUBMISSIONS_URL}/${encodeURIComponent(item.id)}`, { method: "DELETE" });
      if (!res.ok) setProblem(httpErrorMessage(res.status, await res.json().catch(() => ({}))));
    } catch (err) {
      setProblem((err as Error).message);
    }
    await load();
    setBusy(false);
    setAsking(null);
    title.current?.focus({ preventScroll: true });
  };

  if (!list.length && !problem) return null;

  return (
    <section className="cc-jobs" aria-labelledby="cc-sent-title">
      <h2 id="cc-sent-title" className="cc-jobs-title" ref={title} tabIndex={-1}>Cards you sent</h2>
      {problem && <p className="form-error" role="alert">{problem}</p>}
      <ul className="cc-job-list">
        {list.map((item) => (
          <li key={item.id} className="cc-job">
            <div className="cc-job-main">
              <strong className="cc-job-title">{submissionTitle(item)}</strong>
              <span className="cc-kind">{statusText(item.status)}</span>
            </div>
            <p className="cc-job-text">
              {[item.author, `Sent ${ago(item.createdAt).toLowerCase()}`].filter(Boolean).join(" · ")}
              {item.status === "declined" && item.reason ? `. Reason: ${item.reason}` : ""}
            </p>
            <div className="cc-job-actions">
              {item.status === "approved" && item.slug && (
                <button type="button" className="primary-btn" aria-label={`Open the book: ${submissionTitle(item)}`} onClick={() => openCard(item.slug as string).catch((err: Error) => setProblem(err.message))}>
                  Open the book
                </button>
              )}
              {item.status === "waiting" && (
                <button type="button" className="back-btn" aria-label={`Withdraw ${submissionTitle(item)}`} onClick={() => setAsking(item)}>Withdraw</button>
              )}
            </div>
          </li>
        ))}
      </ul>
      {asking && (
        <ConfirmDialog title={`Withdraw ${submissionTitle(asking)}?`} confirm="Withdraw" cancel="Keep it" busy={busy} onConfirm={() => void withdraw(asking)} onCancel={() => setAsking(null)}>
          It is removed and the Lantern admin will not see it.
        </ConfirmDialog>
      )}
    </section>
  );
}
