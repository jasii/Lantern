import { useState } from "react";
import { getJson, sendJson } from "../lib/api";
import { Avatar } from "../components/Avatar";
import { roleLabel } from "../lib/profiles";
import { InviteLinks } from "./InviteLinks";
import type { Member } from "./types";

interface Props {
  adults: Member[];
  meId: string;
  /** Opens this person's own account settings. */
  onEditMe: () => void;
  reload: () => void;
  onChanged: () => Promise<void>;
  onError: (message: string) => void;
}

type Pending = { kind: "remove" | "owner"; member: Member };

/** Owner only: the household's adults, and the links that bring new parents in. */
export function AdultsPanel({ adults, meId, onEditMe, reload, onChanged, onError }: Props) {
  const [pending, setPending] = useState<Pending | null>(null);
  const [busy, setBusy] = useState(false);

  const confirm = async () => {
    if (!pending) return;
    setBusy(true);
    onError("");
    try {
      if (pending.kind === "remove") await getJson(`/api/household/parents/${pending.member.id}`, { method: "DELETE" });
      else await sendJson("/api/household/owner", "POST", { user_id: pending.member.id });
      const handedOver = pending.kind === "owner";
      setPending(null);
      reload();
      // After a hand-over this person is a parent now, so the screens that need an owner close.
      if (handedOver) await onChanged();
    } catch (err) {
      onError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <InviteLinks
      title="Adults"
      whenNeeded
      listUrl="/api/household/invites"
      createUrl="/api/household/invites"
      revokeUrl={(id) => `/api/household/invites/${id}`}
      createLabel="Invite a parent"
      hint="Send the link to another adult. It works once and expires in 7 days. If they already have an account here, the family is added to it."
      onError={onError}
    >
      <ul className="fam-rows">
        {adults.map((a) => (
          <li key={a.id}>
            <Avatar who={a} size="sm" />
            <div>
              <strong>{a.username}{a.id === meId && " (you)"}</strong>
              <span className="adm-sub">{roleLabel(a.role)}</span>
            </div>
            {a.id === meId && <button type="button" className="back-btn" aria-label="Edit your account" onClick={onEditMe}>Edit</button>}
            {a.role === "parent" && (
              <div className="fam-row-actions">
                <button type="button" className="back-btn" disabled={busy} onClick={() => setPending({ kind: "owner", member: a })}>Make owner</button>
                <button type="button" className="danger-btn" disabled={busy} onClick={() => setPending({ kind: "remove", member: a })}>Remove</button>
              </div>
            )}
          </li>
        ))}
      </ul>
      {pending && (
        <div className="adm-confirm" role="alertdialog" aria-label="Confirm">
          {pending.kind === "owner" ? (
            <p>Hand ownership to {pending.member.username}? You become a parent and can no longer add or remove people. Only the new owner can give it back.</p>
          ) : (
            <p>Remove {pending.member.username} from this family? Their account stays, and so do any other families they are in. Shared tablets they set up will need to be set up again.</p>
          )}
          <div className="modal-actions">
            <button type="button" className="back-btn" autoFocus disabled={busy} onClick={() => setPending(null)}>Cancel</button>
            <button type="button" className={pending.kind === "remove" ? "danger-btn" : "primary-btn"} disabled={busy} onClick={confirm}>
              {pending.kind === "owner" ? "Hand over ownership" : "Remove"}
            </button>
          </div>
        </div>
      )}
    </InviteLinks>
  );
}
