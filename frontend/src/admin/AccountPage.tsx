import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { NEW_ACCOUNT } from "../app/route";
import { LoadError } from "../components/LoadError";
import { Loading } from "../components/Loading";
import { LookFields } from "../components/LookFields";
import { PhotoButtons } from "../components/PhotoButtons";
import { ChildPage } from "../household/ChildPage";
import { PlayerLayoutEditor } from "../household/PlayerLayoutEditor";
import { getJson, sendJson } from "../lib/api";
import { accountAvatarPhotoUrl, deleteAvatarPhoto, uploadAvatarPhoto } from "../lib/avatarPhoto";
import { chosenPasswordProblem } from "../lib/password";
import { resolveLayout, type PlayerLayout } from "../lib/playerLayout";
import { SignInBox, VolumeBox } from "./AccountBoxes";
import type { Account, AccountOptions } from "./types";

interface PageProps {
  /** The account to edit, or NEW_ACCOUNT. */
  accountId: string;
  /** The signed-in server admin. */
  meId: string;
  /** Goes back to where the page was opened. */
  onClose: () => void;
  onSaved: () => unknown;
  onDeleted: () => void;
  /** Asks for the library again, after a child is edited. */
  libraryChanged: () => void;
}

/** The page that adds or edits an account; a child's is the page their parents have, with the account's own settings added. It asks for the account as it is now, so saving never puts back older rules. */
export function AccountPage({ accountId, meId, onClose, onSaved, onDeleted, libraryChanged }: PageProps) {
  const adding = accountId === NEW_ACCOUNT;
  const [found, setFound] = useState<{ account: Account; options: AccountOptions } | null>(null);
  const [error, setError] = useState("");
  const [attempt, setAttempt] = useState(0);
  const close = useRef(onClose);
  close.current = onClose;

  useEffect(() => {
    if (adding) return;
    let stale = false;
    // An account that is gone has no options: the list of accounts settles that, so only its own failure matters then.
    const options = getJson<AccountOptions>(`/api/admin/users/${accountId}/options`);
    options.catch(() => {});
    getJson<{ users: Account[] }>("/api/admin/users").then(async ({ users }) => {
      const account = users.find((u) => u.id === accountId);
      return account && { account, options: await options };
    }).then(
      (page) => {
        if (stale) return;
        if (page) setFound(page);
        else close.current(); // An address for an account that is not there (any more).
      },
      (err: Error) => {
        if (!stale) setError(err.message);
      },
    );
    return () => {
      stale = true;
    };
  }, [accountId, adding, attempt]);

  if (adding) return <AccountForm account={null} self={false} onClose={onClose} onSaved={onSaved} onDeleted={onDeleted} />;
  if (found) {
    const { account, options } = found;
    if (account.role === "kid" && options.family) {
      return (
        <ChildPage
          child={{ ...account, role: "kid" }}
          account={account}
          cards={options.family.cards}
          castDevices={options.family.castDevices}
          familyName={options.family.name}
          isOwner
          onClose={onClose}
          onRemoved={onDeleted}
          onLeave={() => {
            onSaved();
            libraryChanged();
          }}
        />
      );
    }
    return <AccountForm account={account} playerLayout={options.playerLayout} self={account.id === meId} onClose={onClose} onSaved={onSaved} onDeleted={onDeleted} />;
  }
  return (
    <div className="child-page">
      <header className="child-head"><h2>Edit account</h2></header>
      {error ? <LoadError message={error} onRetry={() => { setError(""); setAttempt((n) => n + 1); }} /> : <Loading />}
    </div>
  );
}

interface FormProps extends Omit<PageProps, "accountId" | "meId" | "libraryChanged"> {
  account: Account | null; // null adds a new one
  /** Their saved player layout; not used while adding. */
  playerLayout?: unknown;
  self: boolean;
}

export function AccountForm({ account, playerLayout, self, onClose, onSaved, onDeleted }: FormProps) {
  const heading = useRef<HTMLHeadingElement>(null);
  const [username, setUsername] = useState(account?.username ?? "");
  const [password, setPassword] = useState("");
  const [role, setRole] = useState<Account["role"]>(account?.role ?? "kid");
  const [pin, setPin] = useState("");
  const [clearPin, setClearPin] = useState(false);
  const [volume, setVolume] = useState(account?.max_volume ?? 85);
  const [avatar, setAvatar] = useState(account?.avatar ?? "");
  const [color, setColor] = useState(account?.color ?? "");
  const [active, setActive] = useState(account ? !!account.is_active : true);
  const [photoUrl, setPhotoUrl] = useState(account?.avatarUrl ?? null);
  const [photoBusy, setPhotoBusy] = useState(false);
  const layoutAtOpen = useMemo(() => resolveLayout(playerLayout), [playerLayout]);
  const [layout, setLayout] = useState<PlayerLayout>(layoutAtOpen);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => heading.current?.focus({ preventScroll: true }), []);

  const run = async (work: () => Promise<unknown>) => {
    setError("");
    setBusy(true);
    try {
      await work();
      onClose();
    } catch (err) {
      setError((err as Error).message);
      setConfirming(false);
      setBusy(false);
    }
  };

  const hasPin = !!account?.has_pin; // The server sends 0 or 1, and a bare 0 would show on the page.
  // The server refuses to change your own PIN here once you have one: it is changed where the current PIN is asked for.
  const ownPinElsewhere = self && hasPin && !!account?.households?.length;

  // A photo is saved at once, not with the rest of the page.
  const changePhoto = async (work: (url: string) => Promise<string | null>) => {
    if (!account) return;
    setError("");
    setPhotoBusy(true);
    try {
      setPhotoUrl(await work(accountAvatarPhotoUrl(account.id)));
      await onSaved();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setPhotoBusy(false);
    }
  };

  const save = (e: FormEvent) => {
    e.preventDefault();
    const problem = password && !self ? chosenPasswordProblem(password, username) : "";
    if (problem) return setError(problem);
    const body: Record<string, unknown> = { username: username.trim(), max_volume: volume, avatar, color };
    // Only a new choice is sent: the server gives out Child and Admin, but not the Parent role of someone who joined a family.
    if (role !== account?.role) body.role = role;
    if (password && !self) body.password = password;
    run(async () => {
      if (!account) {
        await sendJson("/api/admin/users", "POST", { ...body, parent_pin: pin || null });
      } else {
        if (!ownPinElsewhere) {
          if (clearPin) body.parent_pin = "";
          else if (pin) body.parent_pin = pin;
        }
        body.is_active = active;
        await sendJson(`/api/admin/users/${account.id}`, "PATCH", body);
        if (JSON.stringify(layout) !== JSON.stringify(layoutAtOpen)) await sendJson(`/api/admin/users/${account.id}/player-layout`, "PUT", layout);
      }
      await onSaved();
    });
  };

  const remove = () =>
    run(async () => {
      await getJson(`/api/admin/users/${account!.id}`, { method: "DELETE" });
      onDeleted();
    });

  const pinBox = (
    <fieldset className="adm-rules">
      <legend>PIN</legend>
      {ownPinElsewhere ? (
        <p className="summary-hint adm-note">
          Change your own PIN under <a href="#/family/account">Family, Account</a>, where you confirm the current one.
        </p>
      ) : (
        <>
          <label>
            <span>{hasPin ? "New PIN" : "PIN"}</span>
            <input type="password" inputMode="numeric" pattern="[0-9]*" maxLength={8} autoComplete="off" title="4 to 8 numbers" disabled={clearPin} placeholder={hasPin ? "Leave blank to keep the current one" : "Optional, 4 to 8 numbers"} value={pin} onChange={(e) => setPin(e.target.value)} />
          </label>
          {hasPin && (
            <label className="adm-check">
              <input type="checkbox" checked={clearPin} onChange={(e) => setClearPin(e.target.checked)} />
              <span>Remove the current PIN</span>
            </label>
          )}
        </>
      )}
    </fieldset>
  );

  return (
    <div className="child-page">
      <header className="child-head">
        <h2 ref={heading} tabIndex={-1}>{account ? `Edit ${account.username}` : "Add account"}</h2>
        {account && !self && !confirming && (
          <button type="button" className="danger-btn" disabled={busy} onClick={() => setConfirming(true)}>Delete account</button>
        )}
      </header>
      {confirming && (
        <div className="panel adm-confirm child-confirm" role="alertdialog" aria-label="Confirm">
          <p>Delete {account!.username}? Their listening history and saved progress go too. This can't be undone.{account!.role !== "kid" && " Shared tablets they set up will need to be set up again."}</p>
          <div className="modal-actions">
            <button type="button" className="back-btn" autoFocus disabled={busy} onClick={() => setConfirming(false)}>Keep account</button>
            <button type="button" className="danger-btn" disabled={busy} onClick={remove}>Delete</button>
          </div>
        </div>
      )}
      <form className="stack-form child-form" autoComplete="off" onSubmit={save}>
        <div className="child-cols">
          <div className="child-col">
            <fieldset className="adm-rules">
              <legend>Profile</legend>
              <label>
                <span>Username</span>
                <input type="text" autoComplete="off" autoCapitalize="none" spellCheck={false} required value={username} onChange={(e) => setUsername(e.target.value)} />
              </label>
              <LookFields name={username} avatar={avatar} onAvatar={setAvatar} color={color} onColor={setColor} photoUrl={photoUrl}>
                {account && <PhotoButtons hasPhoto={!!photoUrl} busy={photoBusy || busy} onPick={(file) => changePhoto((url) => uploadAvatarPhoto(url, file))} onRemove={() => changePhoto(deleteAvatarPhoto)} />}
              </LookFields>
            </fieldset>
            {pinBox}
          </div>

          <div className="child-col">
            <SignInBox account={account} self={self} busy={busy} password={password} onPassword={setPassword} role={role} onRole={setRole} active={active} onActive={setActive} />
            <VolumeBox volume={volume} onVolume={setVolume} />
          </div>
        </div>

        {account && (
          <fieldset className="adm-rules">
            <legend>Player layout</legend>
            <PlayerLayoutEditor layout={layout} onChange={setLayout} who={username.trim() || "this person"} />
          </fieldset>
        )}

        <div className="cc-bar child-bar">
          {error && <p className="form-error" role="alert">{error}</p>}
          <div className="cc-bar-act">
            <button type="button" className="back-btn" disabled={busy} onClick={onClose}>Cancel</button>
            <button type="submit" className="primary-btn" disabled={busy}>{account ? "Save changes" : "Add account"}</button>
          </div>
        </div>
      </form>
    </div>
  );
}
