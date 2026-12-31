import { useCallback, useState } from "react";
import { sendJson } from "../lib/api";
import { CardLink, Cover, Empty } from "./bits";
import { ago } from "./format";
import type { Approvals } from "./types";
import { useLoad } from "./useLoad";
import { Loading } from "../components/Loading";

/** New cards waiting for a parent, shown when at least one kid needs approval. */
export function ApprovalsPanel({ active, revision, always = false }: { active: boolean; revision: number; /** Show the panel with an empty note even when no child needs approval. */ always?: boolean }) {
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const report = useCallback((message: string) => setError(message), []);
  const approvals = useLoad<Approvals>(active ? `/api/admin/approvals?r=${revision}` : null, report);
  const data = approvals.data;
  if (!data && always) return error ? <p className="form-error" role="alert">{error}</p> : <Loading />;
  if (!data || (data.kids === 0 && !always)) return null;

  const run = async (work: () => Promise<unknown>) => {
    setError("");
    setBusy(true);
    try {
      await work();
      approvals.reload();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="panel" aria-labelledby="approvals-title">
      <div className="panel-header">
        <h2 id="approvals-title">New cards waiting{data.cards.length > 0 && <> <span className="adm-badge">{data.cards.length}</span></>}</h2>
        {data.cards.length > 1 && (
          <button type="button" className="back-btn" disabled={busy} onClick={() => run(() => sendJson("/api/admin/approvals", "POST", {}))}>
            Approve all
          </button>
        )}
      </div>
      {error && <p className="form-error" role="alert">{error}</p>}
      {data.cards.length === 0 ? (
        <Empty>{data.kids === 0 ? "Nothing to approve. Turn on \"New books need my approval\" for a child to review new uploads first." : "Nothing waiting. New uploads for children who need approval show up here."}</Empty>
      ) : (
        <ul className="adm-approvals">
          {data.cards.map((c) => (
            <li key={c.slug}>
              <Cover url={c.coverUrl} />
              <div>
                <strong><CardLink slug={c.slug} title={c.title} /></strong>
                <span className="adm-sub">{[c.author, `Added ${ago(c.addedAt)}`].filter(Boolean).join(" · ")}</span>
              </div>
              <button
                type="button"
                className="primary-btn"
                disabled={busy}
                aria-label={`Approve ${c.title}`}
                onClick={() => run(() => sendJson(`/api/admin/approvals/${encodeURIComponent(c.slug)}`, "POST", {}))}
              >
                Approve
              </button>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
