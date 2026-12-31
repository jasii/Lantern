import { useEffect, useRef, useState, type FormEvent } from "react";
import { sendJson } from "../lib/api";
import { checkAddress, type AbsSource } from "../lib/absSources";
import { ago } from "../admin/format";

const BASE = "/api/admin/abs-sources";

interface Props {
  sources: AbsSource[];
  /** Reads the server list again (after a change, or a test). */
  reload: () => Promise<void>;
  onError: (message: string) => void;
}

/**
 * The server admin's Audiobookshelf servers: add, test, edit, remove. With none yet it is a clear prompt to
 * connect one; otherwise a "Servers" disclosure that stays out of the way.
 */
export function AbsServers({ sources, reload, onError }: Props) {
  const [dialog, setDialog] = useState<{ kind: "edit"; source: AbsSource | null } | { kind: "delete"; source: AbsSource } | null>(null);
  const [testing, setTesting] = useState("");
  const [notice, setNotice] = useState("");

  const test = async (source: AbsSource) => {
    setTesting(source.id);
    setNotice("");
    try {
      const res = await sendJson<{ ok: boolean; error?: string; username?: string }>(`${BASE}/${source.id}/test`, "POST", {});
      setNotice(res.ok ? `${source.name}: connected${res.username ? ` as ${res.username}` : ""}.` : `${source.name}: ${res.error}`);
    } catch (err) {
      onError((err as Error).message);
    }
    setTesting("");
    void reload();
  };

  const saved = async (id: string, isNew: boolean) => {
    setDialog(null);
    await reload();
    if (isNew) {
      // Try it straight away, so the status line says whether it worked.
      try {
        const res = await sendJson<{ ok: boolean; error?: string }>(`${BASE}/${id}/test`, "POST", {});
        setNotice(res.ok ? "Connected." : (res.error ?? ""));
      } catch (err) {
        onError((err as Error).message);
      }
      void reload();
    }
  };

  const none = sources.length === 0;

  return (
    <>
      {none ? (
        <section className="cc-connect" aria-labelledby="cc-connect-title">
          <h3 id="cc-connect-title" className="cc-col-title">Connect a server</h3>
          <p>Lantern can turn books from your Audiobookshelf server into cards. Add its address and an API key to begin.</p>
          <p className="adm-sub">Create the key in Audiobookshelf under Settings, then API Keys. Lantern only reads. The key stays on this server.</p>
          <button type="button" className="primary-btn" onClick={() => setDialog({ kind: "edit", source: null })}>Connect a server</button>
          {notice && <p className="adm-sub" role="status">{notice}</p>}
        </section>
      ) : (
        <details className="cc-servers">
          <summary>Servers <span className="cc-kind">{sources.length}</span></summary>
          <ul className="abs-servers">
            {sources.map((s) => (
              <li key={s.id}>
                <div className="abs-server-main">
                  <strong>{s.name}</strong>
                  <span className="adm-sub">{s.baseUrl}</span>
                  <span className={s.lastError ? "abs-status abs-bad" : "abs-status"}>
                    {s.lastError ? `Last problem: ${s.lastError}` : s.lastOkAt ? `Last connected ${ago(s.lastOkAt)}` : "Not tested yet"}
                    {s.hasKey ? "" : " · No key"}
                  </span>
                </div>
                <div className="fam-row-actions">
                  <button type="button" className="back-btn" disabled={testing === s.id} onClick={() => void test(s)}>{testing === s.id ? "Testing…" : "Test"}</button>
                  <button type="button" className="back-btn" onClick={() => setDialog({ kind: "edit", source: s })}>Edit</button>
                  <button type="button" className="danger-btn" onClick={() => setDialog({ kind: "delete", source: s })}>Remove</button>
                </div>
              </li>
            ))}
          </ul>
          <div className="fam-actions">
            <button type="button" className="back-btn" onClick={() => setDialog({ kind: "edit", source: null })}>Add a server</button>
          </div>
          {notice && <p className="adm-sub" role="status">{notice}</p>}
          <p className="adm-sub">API keys are kept on this server and never shown again. Audio and covers come through Lantern, so Audiobookshelf can stay private.</p>
        </details>
      )}
      {dialog?.kind === "edit" && <SourceDialog source={dialog.source} onClose={() => setDialog(null)} onSaved={saved} />}
      {dialog?.kind === "delete" && (
        <DeleteDialog
          source={dialog.source}
          onClose={() => setDialog(null)}
          onDone={() => {
            setDialog(null);
            void reload();
          }}
        />
      )}
    </>
  );
}

function useDialog() {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => ref.current?.showModal(), []);
  return ref;
}

function SourceDialog({ source, onClose, onSaved }: { source: AbsSource | null; onClose: () => void; onSaved: (id: string, isNew: boolean) => void }) {
  const ref = useDialog();
  const [name, setName] = useState(source?.name ?? "");
  const [address, setAddress] = useState(source?.baseUrl ?? "");
  const [key, setKey] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  // The stored key belongs to the address it was given for, so a new address needs it again.
  const moved = !!source && address.trim().replace(/\/+$/, "") !== source.baseUrl;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    const bad = checkAddress(address);
    if (bad) {
      setError(bad);
      return;
    }
    setBusy(true);
    setError("");
    try {
      if (source) {
        // An empty key box keeps the stored key (the server refuses that when the address changed).
        await sendJson(`${BASE}/${source.id}`, "PATCH", { name: name.trim(), baseUrl: address.trim(), apiKey: key.trim() });
        onSaved(source.id, false);
      } else {
        const created = await sendJson<AbsSource>(BASE, "POST", { name: name.trim(), baseUrl: address.trim(), apiKey: key.trim() });
        onSaved(created.id, true);
      }
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="abs-title" onClose={onClose}>
      <h2 id="abs-title">{source ? `Edit ${source.name}` : "Add an Audiobookshelf server"}</h2>
      <form className="stack-form" autoComplete="off" onSubmit={submit}>
        <label>
          <span>Name</span>
          <input type="text" required maxLength={60} value={name} onChange={(e) => setName(e.target.value)} />
        </label>
        <label>
          <span>Address</span>
          <input type="url" required maxLength={300} placeholder="https://audiobooks.example.com" autoCapitalize="none" spellCheck={false} value={address} onChange={(e) => setAddress(e.target.value)} />
        </label>
        <label>
          <span>API key</span>
          <input
            type="password"
            required={!source || moved}
            autoComplete="new-password"
            spellCheck={false}
            placeholder={moved ? "Enter the key again for the new address" : source ? "Leave blank to keep the current key" : ""}
            value={key}
            onChange={(e) => setKey(e.target.value)}
          />
        </label>
        <p className="adm-sub">Create the key in Audiobookshelf under Settings, then API Keys. Lantern only reads.</p>
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="modal-actions">
          <button type="button" className="back-btn" disabled={busy} onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="primary-btn" disabled={busy}>{source ? "Save" : "Add server"}</button>
        </div>
      </form>
    </dialog>
  );
}

function DeleteDialog({ source, onClose, onDone }: { source: AbsSource; onClose: () => void; onDone: () => void }) {
  const ref = useDialog();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    try {
      await sendJson(`${BASE}/${source.id}`, "DELETE", {});
      onDone();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="abs-del" onClose={onClose}>
      <h2 id="abs-del">Remove {source.name}?</h2>
      <form className="stack-form" onSubmit={submit}>
        <p className="adm-sub">Lantern forgets this server and its key. Audiobookshelf itself is not touched.</p>
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="modal-actions">
          <button type="button" className="back-btn" autoFocus disabled={busy} onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="danger-btn" disabled={busy}>Remove server</button>
        </div>
      </form>
    </dialog>
  );
}
