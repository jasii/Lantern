import { useCallback, useEffect, useId, useState, type ReactNode } from "react";
import { getJson, sendJson } from "../lib/api";
import { expiresText, inviteUrl } from "../lib/households";
import { Empty } from "../admin/bits";
import type { InviteRow } from "./types";

const STORE = "lantern.inviteTokens";

// The server keeps only a hash of each token, so the link can be copied only on the page that made it.
// Tokens made in this browser tab are kept for the session, so a reload doesn't lose them.
export function readTokens(): Record<string, string> {
  try {
    return JSON.parse(sessionStorage.getItem(STORE) || "{}");
  } catch {
    return {};
  }
}

export function saveToken(id: string, token: string) {
  try {
    sessionStorage.setItem(STORE, JSON.stringify({ ...readTokens(), [id]: token }));
  } catch {
    // Private windows can refuse storage; the link is then copyable until the page reloads.
  }
}

interface Props {
  title?: string;
  /** Show the hint and the list only once there is a link to talk about. */
  whenNeeded?: boolean;
  /** Shown between the heading and the links. */
  children?: ReactNode;
  listUrl: string;
  createUrl: string;
  revokeUrl: (id: string) => string;
  createLabel: string;
  /** One line above the links. */
  hint: string;
  onError: (message: string) => void;
  /** Show only some of the listed invites (the rest are shown elsewhere). */
  only?: (invites: InviteRow[]) => InviteRow[];
}

/** A panel of pending invite links: make one, copy it, revoke it. */
export function InviteLinks({ listUrl, createUrl, revokeUrl, createLabel, hint, onError, only, title = "Invite links", whenNeeded, children }: Props) {
  const [invites, setInvites] = useState<InviteRow[] | null>(null);
  const [tokens, setTokens] = useState(readTokens);
  const [busy, setBusy] = useState(false);
  const [copied, setCopied] = useState("");
  // The link just made, shown in full so it can be selected by hand if copying is blocked.
  const [fresh, setFresh] = useState("");
  const headingId = useId();

  const load = useCallback(async () => {
    try {
      const all = (await getJson<{ invites: InviteRow[] }>(listUrl)).invites;
      setInvites(only ? only(all) : all);
    } catch (err) {
      onError((err as Error).message);
    }
  }, [listUrl, onError, only]);
  useEffect(() => void load(), [load]);

  const copy = async (id: string) => {
    const url = inviteUrl(location.origin, tokens[id]);
    try {
      await navigator.clipboard.writeText(url);
      setCopied(id);
      setTimeout(() => setCopied((c) => (c === id ? "" : c)), 2500);
    } catch {
      setFresh(url);
      onError("Couldn't copy. Select the link below and copy it by hand.");
    }
  };

  const create = async () => {
    setBusy(true);
    onError("");
    try {
      const made = await sendJson<{ id: string; token: string }>(createUrl, "POST", {});
      saveToken(made.id, made.token);
      setTokens(readTokens());
      setFresh(inviteUrl(location.origin, made.token));
      await load();
      setCopied("");
    } catch (err) {
      onError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const revoke = async (id: string) => {
    setBusy(true);
    onError("");
    try {
      await getJson(revokeUrl(id), { method: "DELETE" });
      setFresh("");
      await load();
    } catch (err) {
      onError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="panel" aria-labelledby={headingId}>
      <div className={`panel-header${children ? "" : " panel-header-stack"}`}>
        <h2 id={headingId}>{title}</h2>
        <button type="button" className="primary-btn" disabled={busy} onClick={create}>{createLabel}</button>
      </div>
      {children}
      {(!whenNeeded || fresh || !!invites?.length) && <p className="adm-sub fam-invite-hint">{hint}</p>}
      {fresh && (
        <label className="fam-fresh">
          <span>New link (works once, for 7 days)</span>
          <input type="text" readOnly value={fresh} onFocus={(e) => e.currentTarget.select()} />
        </label>
      )}
      {!whenNeeded && invites && invites.length === 0 && <Empty>No links waiting.</Empty>}
      {invites && invites.length > 0 && (
        <ul className="fam-list">
          {invites.map((i) => (
            <li key={i.id}>
              <div>
                <strong>Link made {new Date(i.createdAt * 1000).toLocaleDateString()}</strong>
                <span className="adm-sub">
                  {expiresText(i.expiresAt)}
                  {!tokens[i.id] && " · Its link was only shown when it was made. Revoke it and make a new one to share again."}
                </span>
              </div>
              {tokens[i.id] && (
                <button type="button" className="back-btn" onClick={() => copy(i.id)}>{copied === i.id ? "Copied" : "Copy link"}</button>
              )}
              <button type="button" className="danger-btn" disabled={busy} onClick={() => revoke(i.id)}>Revoke</button>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
