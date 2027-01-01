import { useRef, useState, type FormEvent } from "react";
import { api, sendJson } from "../../lib/api";
import { registerBiometrics } from "../../lib/webauthn";
import { useAdmin } from "../context";
import { count } from "../format";
import { SettingGroup, SettingRow } from "./Setting";
import { buildAiSnippets } from "./aiConnect";
import { useLoad } from "../useLoad";
import { DEFAULT_EXPIRY, EXPIRY_OPTIONS, SCOPE_LABELS, expiryText, scopeText, type TokenScope } from "../../lib/tokens";

export interface Token {
  id: string;
  name: string;
  created_at: number;
  expires_at?: number | null;
  scope?: string;
}

function Biometrics() {
  const [status, setStatus] = useState("");
  const register = async () => {
    if (!window.PublicKeyCredential) return setStatus("Fingerprint and face unlock isn't available in this browser.");
    try {
      if (await registerBiometrics()) setStatus("Done. This device now unlocks Parent mode with fingerprint or face.");
    } catch (err) {
      setStatus(`Couldn't set it up: ${(err as Error).message}`);
    }
  };
  return (
    <SettingRow
      title="Fingerprint or face unlock"
      note={<span role="status">{status || "Unlocks Parent mode on this device. Needs a secure (https) address."}</span>}
    >
      <button type="button" className="back-btn" onClick={register}>Set up</button>
    </SettingRow>
  );
}

function Tokens({ tokens, reload }: { tokens?: Token[]; reload: () => void }) {
  const { onError } = useAdmin();
  const [name, setName] = useState("");
  const [expiry, setExpiry] = useState(DEFAULT_EXPIRY);
  const [scope, setScope] = useState<TokenScope>("full");
  const [created, setCreated] = useState("");

  const create = async (e: FormEvent) => {
    e.preventDefault();
    const days = EXPIRY_OPTIONS.find((o) => o.key === expiry)?.days ?? null;
    try {
      setCreated((await sendJson<{ token: string }>("/api/auth/tokens", "POST", { name, expires_days: days, scope })).token);
      setName("");
      reload();
    } catch (err) {
      onError((err as Error).message);
    }
  };
  const revoke = async (id: string) => {
    try {
      await api(`/api/auth/tokens/${id}`, { method: "DELETE" });
      reload();
    } catch (err) {
      onError((err as Error).message);
    }
  };

  return (
    <SettingGroup title="Device tokens" state={tokens && (tokens.length ? count(tokens.length, "token") : "None yet")}>
      <ul className="set-list">
        {tokens?.map((t) => (
          <li key={t.id}>
            <div className="set-text">
              <strong>{t.name}</strong>
              <span className="adm-sub">
                <span className={expiryText(t.expires_at).startsWith("Expired") ? "token-expired" : undefined}>{expiryText(t.expires_at)}</span>
                {" · "}{scopeText(t.scope)}{" · "}
                <span title={new Date(t.created_at * 1000).toLocaleString()}>Created {new Date(t.created_at * 1000).toLocaleDateString()}</span>
              </span>
            </div>
            <button type="button" className="danger-btn" aria-label={`Revoke ${t.name}`} onClick={() => revoke(t.id)}>Revoke</button>
          </li>
        ))}
      </ul>
      <form className="inline-form token-form" onSubmit={create}>
        <label className="token-field token-name">
          <span>New token</span>
          <input type="text" placeholder="e.g. Living Room Player" required value={name} onChange={(e) => setName(e.target.value)} />
        </label>
        <label className="token-field">
          <span>Expires after</span>
          <select className="select-input" value={expiry} onChange={(e) => setExpiry(e.target.value)}>
            {EXPIRY_OPTIONS.map((o) => <option key={o.key} value={o.key}>{o.label}</option>)}
          </select>
        </label>
        <label className="token-field">
          <span>Can use</span>
          <select className="select-input" value={scope} onChange={(e) => setScope(e.target.value as TokenScope)}>
            {(Object.keys(SCOPE_LABELS) as TokenScope[]).map((key) => <option key={key} value={key}>{SCOPE_LABELS[key]}</option>)}
          </select>
        </label>
        <button type="submit" className="primary-btn">Create</button>
      </form>
      {created && <div className="token-banner" role="status">Copy token now (shown once): {created}</div>}
    </SettingGroup>
  );
}

function CopyBlock({ label, text }: { label: string; text: string }) {
  const [status, setStatus] = useState("");
  const pre = useRef<HTMLPreElement>(null);
  const flash = (msg: string, ms: number) => {
    setStatus(msg);
    setTimeout(() => setStatus(""), ms);
  };
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(text);
      return flash("Copied", 2500);
    } catch {
      // clipboard API is missing on plain http (LAN) addresses
    }
    const el = pre.current;
    if (!el) return;
    const range = document.createRange();
    range.selectNodeContents(el);
    const sel = window.getSelection();
    sel?.removeAllRanges();
    sel?.addRange(range);
    let ok = false;
    try {
      ok = document.execCommand("copy");
    } catch {
      ok = false;
    }
    flash(ok ? "Copied" : "Press Ctrl+C / \u2318C to copy", ok ? 2500 : 6000);
  };
  return (
    <div className="set-copy">
      <pre ref={pre} tabIndex={0} aria-label={`Setup for ${label}`}>{text}</pre>
      <button type="button" className="back-btn" onClick={copy}>{status || "Copy"}</button>
    </div>
  );
}

const AI_APPS = [
  ["claudeCode", "Claude Code"],
  ["antigravity", "Antigravity"],
  ["other", "Other apps"],
] as const;

export function ConnectAi({ onCreated }: { onCreated: () => void }) {
  const { onError } = useAdmin();
  const [token, setToken] = useState("");
  const [busy, setBusy] = useState(false);
  const [app, setApp] = useState<(typeof AI_APPS)[number]>(AI_APPS[0]);
  const make = async () => {
    setBusy(true);
    try {
      setToken((await sendJson<{ token: string }>("/api/auth/tokens", "POST", { name: "AI assistant", scope: "mcp", expires_days: 365 })).token);
      onCreated();
    } catch (err) {
      onError((err as Error).message);
    }
    setBusy(false);
  };
  const snippets = buildAiSnippets(location.origin, token);
  return (
    <SettingGroup title="Connect an AI assistant" state="Let an app such as Claude Code look after your library">
      <p className="summary-hint">Anyone with the token can change the library. It stops working after a year. To cut access, remove it under Device tokens.</p>
      <div className="set-actions">
        <button type="button" className="primary-btn" disabled={busy} onClick={make}>Make a token for AI</button>
        {!token && <span className="summary-hint">Or replace {"<your token>"} below with one you already have.</span>}
      </div>
      {token && <div className="token-banner" role="status">Copy this now, it is shown once: {token}</div>}
      <div className="adm-seg" role="group" aria-label="Setup for">
        {AI_APPS.map((a) => (
          <button type="button" key={a[0]} aria-pressed={a === app} onClick={() => setApp(a)}>{a[1]}</button>
        ))}
      </div>
      <CopyBlock key={app[0]} label={app[1]} text={snippets[app[0]]} />
      <p className="summary-hint">Address: <code>{location.origin}/mcp</code></p>
    </SettingGroup>
  );
}

interface FamilyDevice {
  id: string;
  name: string;
  created_at: number;
  last_used_at: number | null;
  created_by: string | null;
  current: boolean;
}

function FamilyDevices() {
  const { onError } = useAdmin();
  const { data, reload } = useLoad<{ devices?: FamilyDevice[] }>("/api/auth/family-devices", onError);
  const revoke = async (id: string) => {
    try {
      await api(`/api/auth/family-devices/${id}`, { method: "DELETE" });
      reload();
    } catch (err) {
      onError((err as Error).message);
    }
  };
  return (
    <SettingGroup title="Family devices" state={data?.devices && (data.devices.length ? count(data.devices.length, "device") : "None yet")}>
      <p className="summary-hint">Kids pick their own name on these without a password. Make one from your account menu with your PIN. Removing a device sends it back to the normal sign-in.</p>
      <ul className="set-list">
        {data?.devices?.map((d) => (
          <li key={d.id}>
            <div className="set-text">
              <strong>{d.name}{d.current && " (this device)"}</strong>
              <span className="adm-sub">
                Added {new Date(d.created_at * 1000).toLocaleDateString()}{d.created_by ? ` by ${d.created_by}` : ""}
                {d.last_used_at ? `, last used ${new Date(d.last_used_at * 1000).toLocaleDateString()}` : ""}
              </span>
            </div>
            <button type="button" className="danger-btn" aria-label={`Remove ${d.name}`} onClick={() => revoke(d.id)}>Remove</button>
          </li>
        ))}
      </ul>
    </SettingGroup>
  );
}

export function Devices({ tokens, reloadTokens }: { tokens?: Token[]; reloadTokens: () => void }) {
  return (
    <section className="panel set-panel">
      <h2>Devices and other apps</h2>
      <Biometrics />
      <FamilyDevices />
      <Tokens tokens={tokens} reload={reloadTokens} />
      <SettingRow
        title="Other listening apps"
        note={<>In <strong>Lissen</strong> or any Audiobookshelf client, enter <code>{location.origin}</code> and sign in with any account.</>}
      />
    </section>
  );
}
