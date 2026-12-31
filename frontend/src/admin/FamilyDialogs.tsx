import { useEffect, useRef, useState, type FormEvent } from "react";
import { getJson, sendJson } from "../lib/api";
import { saveToken } from "../household/InviteLinks";
import { isNewName, RenameWarning } from "../household/RenameWarning";
import type { AdminHousehold, InviteRow } from "../household/types";
import { inviteUrl } from "../lib/households";
import { chosenPasswordProblem, PASSWORD_HINT } from "../lib/password";
import { count } from "./format";
import type { Account } from "./types";

export type FamilyDialog =
  | { kind: "create" }
  | { kind: "rename"; household: AdminHousehold }
  | { kind: "owner"; household: AdminHousehold }
  | { kind: "delete"; household: AdminHousehold }
  | { kind: "revoke"; invite: InviteRow };

/** Whichever family dialog the Accounts tab has open. `onDone` runs after the server changed something. */
export function FamilyDialogs({ dialog, onClose, onDone }: { dialog: FamilyDialog | null; onClose: () => void; onDone: () => void }) {
  if (!dialog) return null;
  const props = { onClose, onDone };
  switch (dialog.kind) {
    case "create": return <CreateDialog {...props} />;
    case "rename": return <RenameDialog household={dialog.household} {...props} />;
    case "owner": return <OwnerDialog household={dialog.household} {...props} />;
    case "delete": return <DeleteDialog household={dialog.household} {...props} />;
    case "revoke": return <RevokeDialog invite={dialog.invite} {...props} />;
  }
}

/** Shared shell: a modal dialog with an error line. */
function useDialog() {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => ref.current?.showModal(), []);
  return ref;
}

interface DialogProps {
  onClose: () => void;
  onDone: () => void;
}

function CreateDialog({ onClose, onDone }: DialogProps) {
  const ref = useDialog();
  const [name, setName] = useState("");
  const [mode, setMode] = useState<"link" | "now">("link");
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [pin, setPin] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  // The owner link just made. The server keeps only its hash, so this is the one time it is shown.
  const [link, setLink] = useState("");
  const [copied, setCopied] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    const problem = mode === "now" ? chosenPasswordProblem(password, username) : "";
    if (problem) return setError(problem);
    setBusy(true);
    setError("");
    try {
      if (mode === "link") {
        const made = await sendJson<{ id: string; token: string }>("/api/admin/household-invites", "POST", { name: name.trim() });
        saveToken(made.id, made.token);
        setLink(inviteUrl(location.origin, made.token));
        setBusy(false);
      } else {
        await sendJson("/api/admin/households", "POST", { name: name.trim(), owner: { username: username.trim(), password, pin } });
        onDone();
      }
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(link);
      setCopied(true);
    } catch {
      setError("Couldn't copy. Select the link and copy it by hand.");
    }
  };

  const share = () => navigator.share({ title: `Run ${name.trim()} on Lantern`, url: link }).catch(() => {});

  // One dialog element throughout, so the link view replaces the form without reopening it.
  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="hh-title" onClose={link ? onDone : onClose}>
      {link ? (
        <>
        <h2 id="hh-title">{name.trim()} is waiting for its owner</h2>
        <div className="stack-form">
          <label className="fam-fresh">
            <span>Owner link (works once, for 7 days)</span>
            <input type="text" readOnly value={link} onFocus={(e) => e.currentTarget.select()} />
          </label>
          <p className="adm-sub">Send it to the person who will run this family. The server keeps no copy, so copy it now. This browser tab can copy it again from the list until you close the tab.</p>
          {error && <p className="form-error" role="alert">{error}</p>}
          <div className="modal-actions">
            {typeof navigator.share === "function" && <button type="button" className="back-btn" onClick={share}>Share</button>}
            <button type="button" className="back-btn" onClick={copy}>{copied ? "Copied" : "Copy link"}</button>
            <button type="button" className="primary-btn" onClick={() => ref.current?.close()}>Done</button>
          </div>
        </div>
        </>
      ) : (
        <>
      <h2 id="hh-title">Create a family</h2>
      <form className="stack-form" autoComplete="off" onSubmit={submit}>
        <label>
          <span>Family name</span>
          <input type="text" required maxLength={60} value={name} onChange={(e) => setName(e.target.value)} />
        </label>
        <fieldset className="stack-form">
          <label className="adm-check">
            <input type="radio" name="owner-mode" checked={mode === "link"} onChange={() => setMode("link")} />
            <span>Invite the owner with a link</span>
          </label>
          <label className="adm-check">
            <input type="radio" name="owner-mode" checked={mode === "now"} onChange={() => setMode("now")} />
            <span>Set up the owner now</span>
          </label>
        </fieldset>
        {mode === "now" && (
          <>
            <label>
              <span>Owner's username</span>
              <input type="text" required minLength={2} maxLength={40} autoCapitalize="none" spellCheck={false} value={username} onChange={(e) => setUsername(e.target.value)} />
            </label>
            <label>
              <span>Owner's password</span>
              <input type="password" required autoComplete="new-password" aria-describedby="owner-password-hint" value={password} onChange={(e) => setPassword(e.target.value)} />
            </label>
            <span className="summary-hint" id="owner-password-hint">{PASSWORD_HINT}</span>
            <label>
              <span>Owner's PIN</span>
              <input type="password" inputMode="numeric" pattern="[0-9]*" required minLength={4} maxLength={8} title="4 to 8 numbers" value={pin} onChange={(e) => setPin(e.target.value)} />
            </label>
          </>
        )}
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="modal-actions">
          <button type="button" className="back-btn" disabled={busy} onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="primary-btn" disabled={busy}>{mode === "link" ? "Make owner link" : "Create family"}</button>
        </div>
      </form>
        </>
      )}
    </dialog>
  );
}

function RevokeDialog({ invite, onClose, onDone }: DialogProps & { invite: InviteRow }) {
  const ref = useDialog();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError("");
    try {
      await getJson(`/api/admin/household-invites/${invite.id}`, { method: "DELETE" });
      onDone();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="hh-title" onClose={onClose}>
      <h2 id="hh-title">Revoke the owner link for {invite.householdName}?</h2>
      <form className="stack-form" onSubmit={submit}>
        <p className="adm-sub">The link stops working and {invite.householdName} is no longer waiting for an owner.</p>
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="modal-actions">
          <button type="button" className="back-btn" autoFocus disabled={busy} onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="danger-btn" disabled={busy}>Revoke</button>
        </div>
      </form>
    </dialog>
  );
}

function RenameDialog({ household, onClose, onDone }: DialogProps & { household: AdminHousehold }) {
  const ref = useDialog();
  const [name, setName] = useState(household.name);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError("");
    try {
      await sendJson(`/api/admin/households/${household.id}`, "PATCH", { name: name.trim() });
      onDone();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="hh-title" onClose={onClose}>
      <h2 id="hh-title">Rename {household.name}</h2>
      <form className="stack-form" onSubmit={submit}>
        <label>
          <span>Family name</span>
          <input type="text" required maxLength={60} value={name} onChange={(e) => setName(e.target.value)} />
        </label>
        {isNewName(household.name, name) && <RenameWarning of="family" />}
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="modal-actions">
          <button type="button" className="back-btn" disabled={busy} onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="primary-btn" disabled={busy || !name.trim()}>Save name</button>
        </div>
      </form>
    </dialog>
  );
}

function OwnerDialog({ household, onClose, onDone }: DialogProps & { household: AdminHousehold }) {
  const ref = useDialog();
  const [candidates, setCandidates] = useState<{ id: string; username: string }[] | null>(null);
  const [choice, setChoice] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  // The new owner has to be a parent of this household already.
  useEffect(() => {
    getJson<{ users: (Account & { households?: { id: string; role: string }[] })[] }>("/api/admin/users").then(
      ({ users }) => {
        const list = users
          .filter((u) => u.households?.some((h) => h.id === household.id && h.role === "parent"))
          .map((u) => ({ id: u.id, username: u.username }));
        setCandidates(list);
        setChoice(list[0]?.id ?? "");
      },
      (err: Error) => setError(err.message),
    );
  }, [household.id]);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError("");
    try {
      await sendJson(`/api/admin/households/${household.id}/owner`, "POST", { user_id: choice });
      onDone();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="hh-title" onClose={onClose}>
      <h2 id="hh-title">Change owner of {household.name}</h2>
      <form className="stack-form" onSubmit={submit}>
        {candidates && candidates.length === 0 ? (
          <p className="adm-sub">{household.name} has no parent to hand ownership to. The owner invites a parent first.</p>
        ) : (
          <label>
            <span>New owner (now {household.ownerUsername ?? "nobody"})</span>
            <select className="select-input" value={choice} onChange={(e) => setChoice(e.target.value)}>
              {(candidates ?? []).map((c) => (
                <option key={c.id} value={c.id}>{c.username}</option>
              ))}
            </select>
          </label>
        )}
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="modal-actions">
          <button type="button" className="back-btn" disabled={busy} onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="primary-btn" disabled={busy || !choice}>Change owner</button>
        </div>
      </form>
    </dialog>
  );
}

function DeleteDialog({ household, onClose, onDone }: DialogProps & { household: AdminHousehold }) {
  const ref = useDialog();
  const [typed, setTyped] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError("");
    try {
      await sendJson(`/api/admin/households/${household.id}`, "DELETE", { confirm: true });
      onDone();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="hh-title" onClose={onClose}>
      <h2 id="hh-title">Delete {household.name}?</h2>
      <form className="stack-form" autoComplete="off" onSubmit={submit}>
        <p className="adm-sub">
          This deletes the family and its {count(household.children, "child", "children")}, with their listening history. The adults keep their accounts. It can't be undone.
        </p>
        <label>
          <span>Type {household.name} to confirm</span>
          <input type="text" autoComplete="off" value={typed} onChange={(e) => setTyped(e.target.value)} />
        </label>
        {error && <p className="form-error" role="alert">{error}</p>}
        <div className="modal-actions">
          <button type="button" className="back-btn" autoFocus disabled={busy} onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="danger-btn" disabled={busy || typed !== household.name}>Delete family</button>
        </div>
      </form>
    </dialog>
  );
}
