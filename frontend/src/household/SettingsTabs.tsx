import { useState, type FormEvent } from "react";
import { sendJson } from "../lib/api";
import { Avatar } from "../components/Avatar";
import { PhotoButtons } from "../components/PhotoButtons";
import { deleteAvatarPhoto, MY_AVATAR_PHOTO_URL, uploadAvatarPhoto } from "../lib/avatarPhoto";
import { MY_LAYOUT_URL, MY_LISTENING_FOR_URL } from "../lib/households";
import { resolveLayout, type PlayerLayout } from "../lib/playerLayout";
import { PlayerLayoutEditor } from "./PlayerLayoutEditor";
import { ListeningForFields } from "./ListeningForFields";
import type { Member } from "./types";
import type { ListeningFor, User } from "../lib/types";

interface Props {
  user: User;
  /** The family's children, or null until they have loaded. */
  kids: Member[] | null;
  onSaved: () => Promise<void>;
}

const EVERY_PLAY_MINE: ListeningFor = { me: true, children: [] };
const sameListeners = (a: ListeningFor, b: ListeningFor) => a.me === b.me && !!a.usesDailyTime === !!b.usesDailyTime && [...a.children].sort().join() === [...b.children].sort().join();

/** Any adult: their own name, photo and PIN, whose listening their plays count for, and their player. Laid out like the page of a child. */
export function AccountSettings({ user, kids, onSaved }: Props) {
  // Null until edited, so what is saved shows as soon as it loads again.
  const [name, setName] = useState<string | null>(null);
  const [layoutEdit, setLayout] = useState<PlayerLayout | null>(null);
  const [listenersEdit, setListeners] = useState<ListeningFor | null>(null);
  const [currentPin, setCurrentPin] = useState("");
  const [newPin, setNewPin] = useState("");
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState("");
  const [error, setError] = useState("");

  const savedLayout = resolveLayout(user.playerLayout);
  const savedListeners = user.listeningFor ?? EVERY_PLAY_MINE;
  const username = name ?? user.username;
  const layout = layoutEdit ?? savedLayout;
  const listeners = listenersEdit ?? savedListeners;
  const renamed = username.trim() !== user.username;
  const relaid = JSON.stringify(layout) !== JSON.stringify(savedLayout);
  const recounted = !sameListeners(listeners, savedListeners);
  const changed = renamed || relaid || recounted || !!newPin || !!currentPin;

  const reset = () => {
    setName(null);
    setLayout(null);
    setListeners(null);
    setCurrentPin("");
    setNewPin("");
    setError("");
  };

  const run = async (work: () => Promise<unknown>, done: string) => {
    setBusy(true);
    setNote("");
    setError("");
    try {
      await work();
      await onSaved();
      setNote(done);
      return true;
    } catch (err) {
      setError((err as Error).message);
      return false;
    } finally {
      setBusy(false);
    }
  };

  const save = async (e: FormEvent) => {
    e.preventDefault();
    if (currentPin && !newPin) return setError("Enter the new PIN too, or clear the current one.");
    if (!listeners.me && !listeners.children.length) return setError("Pick at least one person to count your listening for.");
    const saved = await run(async () => {
      // First: a wrong PIN stops here, before anything is saved.
      if (renamed || newPin) {
        await sendJson("/api/auth/me", "PATCH", {
          ...(renamed && { username: username.trim() }),
          ...(newPin && { current_pin: currentPin, new_pin: newPin }),
        });
        setCurrentPin("");
        setNewPin("");
      }
      if (recounted) await sendJson(MY_LISTENING_FOR_URL, "PUT", listeners);
      if (relaid) await sendJson(MY_LAYOUT_URL, "PUT", layout);
    }, "Changes saved.");
    if (saved) reset();
  };

  return (
    <div className="child-page">
      <header className="child-head"><h2>Edit {user.username}</h2></header>
      <form className="stack-form child-form" autoComplete="off" onSubmit={save} onChange={() => setNote("")}>
        <div className="child-cols">
          <div className="child-col">
            <fieldset className="adm-rules">
              <legend>Profile</legend>
              <label>
                <span>Name</span>
                <input type="text" required minLength={2} maxLength={40} autoCapitalize="none" spellCheck={false} aria-describedby="account-name-hint" value={username} onChange={(e) => setName(e.target.value)} />
              </label>
              <span className="summary-hint" id="account-name-hint">This is also the name you sign in with.</span>
              <div className="adm-field">
                <span>Picture</span>
                <div className="adm-look">
                  <Avatar who={user} size="sm" />
                  <PhotoButtons
                    hasPhoto={!!user.avatarUrl}
                    busy={busy}
                    onPick={(file) => run(() => uploadAvatarPhoto(MY_AVATAR_PHOTO_URL, file), "Photo saved.")}
                    onRemove={() => run(() => deleteAvatarPhoto(MY_AVATAR_PHOTO_URL), "Photo removed.")}
                  />
                </div>
                <span className="summary-hint">Shown in the account menu and the family lists. JPEG, PNG or WebP, up to 5 MB.</span>
              </div>
            </fieldset>
          </div>

          <div className="child-col">
            <fieldset className="adm-rules">
              <legend>PIN</legend>
              {user.hasParentPin !== false && (
                <label>
                  <span>Current PIN</span>
                  <input type="password" inputMode="numeric" pattern="[0-9]*" maxLength={8} autoComplete="off" required={!!newPin} value={currentPin} onChange={(e) => setCurrentPin(e.target.value)} />
                </label>
              )}
              <label>
                <span>New PIN</span>
                <input type="password" inputMode="numeric" pattern="[0-9]*" maxLength={8} minLength={4} autoComplete="off" title="4 to 8 numbers" placeholder={user.hasParentPin === false ? "4 to 8 numbers" : "Leave blank to keep the current one"} value={newPin} onChange={(e) => setNewPin(e.target.value)} />
              </label>
              <span className="summary-hint">One PIN for you, the same in every family you are in.</span>
            </fieldset>
            {(!kids || kids.length > 0) && <ListeningForFields user={user} kids={kids} value={listeners} onChange={setListeners} />}
          </div>
        </div>

        <fieldset className="adm-rules">
          <legend>Player layout</legend>
          <PlayerLayoutEditor layout={layout} onChange={(next) => (setNote(""), setLayout(next))} />
        </fieldset>

        <div className="cc-bar child-bar">
          {error && <p className="form-error" role="alert">{error}</p>}
          {note && !error && <p className="adm-sub account-note" role="status">{note}</p>}
          <div className="cc-bar-act">
            <button type="button" className="back-btn" disabled={busy || !changed} onClick={reset}>Cancel</button>
            <button type="submit" className="primary-btn" disabled={busy || !changed}>Save changes</button>
          </div>
        </div>
      </form>
    </div>
  );
}
