import { useEffect, useRef, useState, type FormEvent } from "react";
import { SignInBox, VolumeBox } from "../admin/AccountBoxes";
import type { Account } from "../admin/types";
import { getJson, sendJson } from "../lib/api";
import { childAvatarPhotoUrl, deleteAvatarPhoto, uploadAvatarPhoto } from "../lib/avatarPhoto";
import { LoadError } from "../components/LoadError";
import { Loading } from "../components/Loading";
import { LookFields } from "../components/LookFields";
import { PhotoButtons } from "../components/PhotoButtons";
import { ageLine, ageOn, localDate, titleOf } from "../lib/cards";
import { castModeOf, knownChosen, type CastDevice, type CastDevices, type CastMode } from "../lib/cast";
import { childLayoutUrl, joinLimit, MAX_LIMIT_MINUTES, splitLimit } from "../lib/households";
import { chosenPasswordProblem, PASSWORD_HINT, PASSWORD_MIN } from "../lib/password";
import { resolveLayout, type PlayerLayout } from "../lib/playerLayout";
import type { PickCard } from "../lib/types";
import type { ChildRules, Member } from "./types";
import { AppSignIn } from "./AppSignIn";
import { isNewName, RenameWarning } from "./RenameWarning";
import { CastingFields } from "./CastingFields";
import { PlayerLayoutEditor } from "./PlayerLayoutEditor";
import { ShelfEditor } from "./ShelfEditor";

interface Props {
  child: Member | null; // null adds a new one
  /** Set when the server admin edits the child of any family: their account's own settings show too. */
  account?: Account;
  /** The books their family has. */
  cards: PickCard[];
  /** Their family's cast devices, when they are known already; else the signed-in person's family is asked for its own. */
  castDevices?: CastDevice[];
  /** The family they are in, as written in their sign-in for other apps. */
  familyName: string;
  /** Only the owner (and the server admin) adds and removes children. */
  isOwner: boolean;
  /** Goes back to the family. */
  onClose: () => void;
  onRemoved: (id: string) => void;
  /** Called however the page is left: some changes, such as a photo, are saved before "Save changes". */
  onLeave: () => void;
}

const base = (id: string) => `/api/household/children/${id}`;

/** The page that adds or edits a child: name, look, PIN and every listening rule. */
export function ChildPage({ child, account, cards, castDevices, familyName, isOwner, onClose, onRemoved, onLeave }: Props) {
  const heading = useRef<HTMLHeadingElement>(null);
  const editedId = child?.id;
  // A child made by a save that then failed later is edited, not made twice, when the form is saved again.
  const createdId = useRef<string | null>(null);
  const [name, setName] = useState(child?.username ?? "");
  const [avatar, setAvatar] = useState(child?.avatar ?? "");
  const [color, setColor] = useState(child?.color ?? "");
  const [photoUrl, setPhotoUrl] = useState<string | null>(child?.avatarUrl ?? null);
  // A photo picked while adding a child is sent once the child exists.
  const [pendingPhoto, setPendingPhoto] = useState<{ file: File; preview: string } | null>(null);
  const [photoBusy, setPhotoBusy] = useState(false);
  const [hadPin, setHadPin] = useState(false);
  const [pinOn, setPinOn] = useState(false);
  const [pin, setPin] = useState("");
  const [hasApp, setHasApp] = useState(false);
  const [appPassword, setAppPassword] = useState("");
  const [appEditing, setAppEditing] = useState(false);
  const [hours, setHours] = useState("");
  const [minutes, setMinutes] = useState("");
  const [quietStart, setQuietStart] = useState("");
  const [quietEnd, setQuietEnd] = useState("");
  const [approval, setApproval] = useState(false);
  const [birthday, setBirthday] = useState("");
  const [ageFilter, setAgeFilter] = useState(false);
  const [lock, setLock] = useState<{ on: boolean; slug: string | null }>({ on: false, slug: null });
  const [curated, setCurated] = useState(false);
  const [shelf, setShelf] = useState<string[]>([]);
  const [offline, setOffline] = useState<ChildRules["offline"]>("all");
  const [offlinePicked, setOfflinePicked] = useState<string[]>([]);
  // null while no Recap is to be had: the choice is then neither shown nor saved.
  const [recap, setRecap] = useState<boolean | null>(null);
  const [castMode, setCastMode] = useState<CastMode>("off");
  const [castChosen, setCastChosen] = useState<string[]>([]);
  const [castList, setCastList] = useState<CastDevice[]>(castDevices ?? []);
  // null while the family's device list loads, false when it could not be read (the casting choice is then left as it is on the server).
  const [castReady, setCastReady] = useState<boolean | null>(castDevices ? true : null);
  const [shelfAtOpen, setShelfAtOpen] = useState<string[]>([]);
  const [layout, setLayout] = useState<PlayerLayout>(() => resolveLayout(null));
  const [layoutAtOpen, setLayoutAtOpen] = useState<PlayerLayout>(() => resolveLayout(null));
  const [password, setPassword] = useState("");
  const [role, setRole] = useState<Account["role"]>("kid");
  const [active, setActive] = useState(!account || !!account.is_active);
  const [volume, setVolume] = useState(account?.max_volume ?? 100);
  const [loading, setLoading] = useState(!!child);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const [attempt, setAttempt] = useState(0);

  useEffect(() => heading.current?.focus({ preventScroll: true }), []);

  const leave = useRef(onLeave);
  leave.current = onLeave;
  useEffect(() => () => leave.current(), []);

  const askForDevices = !castDevices;
  useEffect(() => {
    if (!askForDevices) return;
    let stale = false;
    getJson<CastDevices>("/api/cast/devices").then(
      (list) => {
        if (stale) return;
        setCastList(list.devices);
        setCastReady(true);
      },
      () => {
        if (!stale) setCastReady(false);
      },
    );
    return () => {
      stale = true;
    };
  }, [askForDevices]);

  useEffect(() => {
    if (!editedId) return;
    let stale = false;
    Promise.all([getJson<ChildRules>(`${base(editedId)}/rules`), getJson<{ slugs: string[] }>(`${base(editedId)}/shelf`), getJson<unknown>(childLayoutUrl(editedId))]).then(
      ([rules, list, savedLayout]) => {
        if (stale) return;
        const limit = splitLimit(rules.dailyLimitMinutes);
        setPhotoUrl(rules.avatarUrl ?? null);
        setHadPin(rules.pin);
        setPinOn(rules.pin);
        setHasApp(rules.hasAppPassword);
        setHours(limit.hours);
        setMinutes(limit.minutes);
        setQuietStart(rules.quietStart ?? "");
        setQuietEnd(rules.quietEnd ?? "");
        setApproval(rules.requireApproval);
        setBirthday(rules.birthday ?? "");
        setAgeFilter(!!rules.ageFilter);
        setLock({ on: rules.storyLock, slug: rules.storyLockSlug });
        setCurated(rules.curated);
        setOffline(rules.offline);
        setOfflinePicked(rules.offlineCards);
        setRecap(rules.recapAvailable ? rules.recap : null);
        setCastMode(castModeOf(rules.castMode));
        setCastChosen(rules.castDevices ?? []);
        setShelf(list.slugs);
        setShelfAtOpen(list.slugs);
        setLayout(resolveLayout(savedLayout));
        setLayoutAtOpen(resolveLayout(savedLayout));
        setLoading(false);
      },
      (err: Error) => {
        // Stay on the loading view: a blank form saved over their rules would wipe them.
        if (!stale) setError(err.message);
      },
    );
    return () => {
      stale = true;
    };
    // By id: the family loading again hands over a new object for the same child, and must not undo what was typed.
  }, [editedId, attempt]);

  const lockedTitle = (() => {
    if (!lock.on || !lock.slug) return "";
    const card = cards.find((c) => c.slug === lock.slug);
    return card ? titleOf(card) : lock.slug;
  })();

  const id = child?.id ?? createdId.current;
  const age = ageOn(birthday);

  useEffect(() => () => {
    if (pendingPhoto) URL.revokeObjectURL(pendingPhoto.preview);
  }, [pendingPhoto]);

  const pickPhoto = async (file: File) => {
    setError("");
    if (!id) {
      setPendingPhoto({ file, preview: URL.createObjectURL(file) });
      return;
    }
    setPhotoBusy(true);
    try {
      setPhotoUrl(await uploadAvatarPhoto(childAvatarPhotoUrl(id), file));
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setPhotoBusy(false);
    }
  };

  const removePhoto = async () => {
    setError("");
    if (pendingPhoto) {
      setPendingPhoto(null);
      return;
    }
    if (!id) return;
    setPhotoBusy(true);
    try {
      setPhotoUrl(await deleteAvatarPhoto(childAvatarPhotoUrl(id)));
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setPhotoBusy(false);
    }
  };

  const lockCurrent = async () => {
    if (!id) return;
    setError("");
    setBusy(true);
    try {
      const rules = await sendJson<ChildRules>(`${base(id)}/lock-current`, "POST", {});
      setLock({ on: rules.storyLock, slug: rules.storyLockSlug });
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const unlock = async () => {
    if (!id) return;
    setError("");
    setBusy(true);
    try {
      const rules = await sendJson<ChildRules>(`${base(id)}/rules`, "PUT", { storyLock: false, storyLockSlug: null });
      setLock({ on: rules.storyLock, slug: rules.storyLockSlug });
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const saveAppPassword = async () => {
    if (!id) return;
    const problem = chosenPasswordProblem(appPassword, name, "The app password");
    if (problem) {
      setError(problem);
      return;
    }
    setError("");
    setBusy(true);
    try {
      const rules = await sendJson<ChildRules>(`${base(id)}/app-password`, "PUT", { password: appPassword });
      setHasApp(rules.hasAppPassword);
      setAppPassword("");
      setAppEditing(false);
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const removeAppPassword = async () => {
    if (!id) return;
    setError("");
    setBusy(true);
    try {
      const rules = await sendJson<ChildRules>(`${base(id)}/app-password`, "DELETE", undefined);
      setHasApp(rules.hasAppPassword);
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const save = async (e: FormEvent) => {
    e.preventDefault();
    setError("");
    const total = joinLimit(hours, minutes);
    if (total !== null && total > MAX_LIMIT_MINUTES) {
      setError("A daily limit can be at most 24 hours.");
      return;
    }
    if (!!quietStart !== !!quietEnd) {
      setError("Set both a start and an end for quiet hours, or neither.");
      return;
    }
    if (pinOn && !hadPin && !pin) {
      setError("Enter a PIN, or turn the PIN off.");
      return;
    }
    const passwordProblem = password ? chosenPasswordProblem(password, name) : "";
    if (passwordProblem) {
      setError(passwordProblem);
      return;
    }
    setBusy(true);
    try {
      let childId = id;
      const trimmed = name.trim();
      if (!childId) {
        const made = await sendJson<{ id: string }>("/api/admin/users", "POST", {
          username: trimmed,
          role: "kid",
          avatar,
          color,
          parent_pin: pinOn && pin ? pin : null,
        });
        childId = made.id;
        createdId.current = childId;
      } else if (child) {
        const changes: Record<string, unknown> = {};
        if (trimmed !== child.username) changes.username = trimmed;
        if (account) {
          if (volume !== account.max_volume) changes.max_volume = volume;
          if (active !== !!account.is_active) changes.is_active = active;
          if (password) changes.password = password;
        }
        if (Object.keys(changes).length) await sendJson(`/api/admin/users/${childId}`, "PATCH", changes);
      }
      const rules: Record<string, unknown> = {
        dailyLimitMinutes: total,
        quietStart: quietStart || null,
        quietEnd: quietEnd || null,
        requireApproval: approval,
        birthday: birthday || null,
        // The box keeps its tick while the date is being retyped (the field is empty then), but never saves without one.
        ageFilter: ageFilter && !!birthday,
        curated,
        offline,
        offlineCards: offlinePicked,
        avatar,
        color,
      };
      if (recap !== null) rules.recap = recap;
      if (castReady === true) {
        rules.castMode = castMode;
        rules.castDevices = knownChosen(castChosen, castList);
      }
      // A string sets the PIN, null removes it, leaving it out keeps the current one.
      if (!pinOn && hadPin) rules.pin = null;
      else if (pinOn && pin) rules.pin = pin;
      await sendJson(`${base(childId)}/rules`, "PUT", rules);
      if (pendingPhoto) {
        setPhotoUrl(await uploadAvatarPhoto(childAvatarPhotoUrl(childId), pendingPhoto.file));
        setPendingPhoto(null);
      }
      if (JSON.stringify(shelf) !== JSON.stringify(shelfAtOpen)) {
        await sendJson(`${base(childId)}/shelf`, "PUT", { slugs: shelf });
      }
      if (JSON.stringify(layout) !== JSON.stringify(layoutAtOpen)) {
        await sendJson(childLayoutUrl(childId), "PUT", layout);
      }
      // Last: once they are an admin, a child's rules can't be saved any more.
      if (account && role !== "kid") await sendJson(`/api/admin/users/${childId}`, "PATCH", { role });
      onClose();
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  const remove = async () => {
    if (!child) return;
    setBusy(true);
    try {
      await getJson(`/api/admin/users/${child.id}`, { method: "DELETE" });
      onRemoved(child.id);
      onClose();
    } catch (err) {
      setError((err as Error).message);
      setConfirming(false);
      setBusy(false);
    }
  };

  return (
    <div className="child-page">
      <header className="child-head">
        <h2 ref={heading} tabIndex={-1}>{child ? `Edit ${child.username}` : "Add a child"}</h2>
        {child && isOwner && !loading && !confirming && (
          <button type="button" className="danger-btn" disabled={busy} onClick={() => setConfirming(true)}>Remove child</button>
        )}
      </header>
      {confirming && (
        <div className="panel adm-confirm child-confirm" role="alertdialog" aria-label="Confirm">
          <p>Remove {child!.username}? Their listening history and saved progress go too. This can't be undone.</p>
          <div className="modal-actions">
            <button type="button" className="back-btn" autoFocus disabled={busy} onClick={() => setConfirming(false)}>Keep</button>
            <button type="button" className="danger-btn" disabled={busy} onClick={remove}>Remove</button>
          </div>
        </div>
      )}
      {loading && !error && <Loading />}
      {loading && error && <LoadError message={error} onRetry={() => { setError(""); setAttempt((n) => n + 1); }} />}
      {!loading && (
        <form className="stack-form child-form" autoComplete="off" onSubmit={save}>
          <div className="child-cols">
            <div className="child-col">
              <fieldset className="adm-rules">
                <legend>Profile</legend>
                <label>
                  <span>Name</span>
                  <input type="text" autoComplete="off" required maxLength={40} value={name} onChange={(e) => setName(e.target.value)} />
                </label>
                {/* Without an app password no app can be signed in as them. */}
                {child && hasApp && isNewName(child.username, name) && <RenameWarning of="child" />}
                <LookFields name={name} avatar={avatar} onAvatar={setAvatar} color={color} onColor={setColor} photoUrl={pendingPhoto?.preview ?? photoUrl}>
                  <PhotoButtons hasPhoto={!!(pendingPhoto || photoUrl)} busy={photoBusy || busy} onPick={pickPhoto} onRemove={removePhoto} />
                </LookFields>
              </fieldset>

              <fieldset className="adm-rules">
                <legend>Birthday and age</legend>
                <label>
                  <span>Birthday</span>
                  <input
                    type="date"
                    max={localDate(new Date())}
                    value={birthday}
                    onChange={(e) => setBirthday(e.target.value)}
                  />
                </label>
                <label className="adm-check">
                  <input type="checkbox" checked={ageFilter && !!birthday} disabled={!birthday || curated} onChange={(e) => setAgeFilter(e.target.checked)} />
                  <span>Only show books for their age</span>
                </label>
                {curated ? (
                  <span className="summary-hint">The curated shelf is on, and the books you pick always show.</span>
                ) : (
                  <>
                    {age !== null && <span className="summary-hint" role="status">{ageLine(cards, age, ageFilter)}</span>}
                    <span className="summary-hint">Books they have started or saved stay when they grow out of them.</span>
                  </>
                )}
              </fieldset>

              <fieldset className="adm-rules">
                <legend>PIN</legend>
                <label className="adm-check">
                  <input type="checkbox" checked={pinOn} onChange={(e) => setPinOn(e.target.checked)} />
                  <span>Ask for a PIN to open this profile</span>
                </label>
                {pinOn && (
                  <label>
                    <span>{hadPin ? "New PIN" : "PIN"}</span>
                    <input type="password" inputMode="numeric" pattern="[0-9]*" maxLength={8} autoComplete="off" title="4 to 8 numbers" placeholder={hadPin ? "Leave blank to keep the current one" : "4 to 8 numbers"} value={pin} onChange={(e) => setPin(e.target.value)} />
                  </label>
                )}
                {!pinOn && <span className="summary-hint">Without a PIN, tapping their name opens straight away.</span>}
              </fieldset>

              {id && (
                <fieldset className="adm-rules">
                  <legend>App password</legend>
                  <AppSignIn name={child?.username ?? name.trim()} family={familyName} server={location.origin} />
                  {appEditing ? (
                    <>
                      <label>
                        <span>{hasApp ? "New app password" : "App password"}</span>
                        <input type="password" autoComplete="new-password" minLength={PASSWORD_MIN} aria-describedby="app-password-hint" value={appPassword} onChange={(e) => setAppPassword(e.target.value)} onKeyDown={(e) => { if (e.key === "Enter") { e.preventDefault(); void saveAppPassword(); } }} />
                      </label>
                      <span className="summary-hint" id="app-password-hint">{PASSWORD_HINT}</span>
                      <div className="adm-rules-row">
                        <button type="button" className="back-btn" disabled={busy} onClick={saveAppPassword}>Save app password</button>
                        <button type="button" className="back-btn" disabled={busy} onClick={() => { setAppEditing(false); setAppPassword(""); }}>Cancel</button>
                      </div>
                    </>
                  ) : (
                    <div className="adm-rules-row">
                      <span>{hasApp ? "App password is set." : "No app password yet."}</span>
                      <button type="button" className="back-btn" disabled={busy} onClick={() => setAppEditing(true)}>{hasApp ? "Change" : "Set"}</button>
                      {hasApp && <button type="button" className="back-btn" disabled={busy} onClick={removeAppPassword}>Remove</button>}
                    </div>
                  )}
                </fieldset>
              )}

              {account && <SignInBox account={account} busy={busy} password={password} onPassword={setPassword} role={role} onRole={setRole} active={active} onActive={setActive} />}
            </div>

            <div className="child-col">
              <fieldset className="adm-rules">
                <legend>Listening rules</legend>
                <div className="adm-rules-row">
                  <label>
                    <span>Daily limit: hours</span>
                    <input type="number" inputMode="numeric" min={0} max={24} placeholder="0" value={hours} onChange={(e) => setHours(e.target.value)} />
                  </label>
                  <label>
                    <span>minutes</span>
                    <input type="number" inputMode="numeric" min={0} max={59} step={5} placeholder="0" value={minutes} onChange={(e) => setMinutes(e.target.value)} />
                  </label>
                </div>
                <span className="summary-hint">Leave both empty for no limit.</span>
                <div className="adm-rules-row">
                  <label>
                    <span>Quiet from</span>
                    <input type="time" value={quietStart} onChange={(e) => setQuietStart(e.target.value)} />
                  </label>
                  <label>
                    <span>until</span>
                    <input type="time" value={quietEnd} onChange={(e) => setQuietEnd(e.target.value)} />
                  </label>
                  <button type="button" className="back-btn" disabled={!quietStart && !quietEnd} onClick={() => (setQuietStart(""), setQuietEnd(""))}>Clear</button>
                </div>
                <span className="summary-hint">Stories pause during quiet hours, by the server's clock. A range like 19:30 to 07:00 runs overnight.</span>
                <label className="adm-check">
                  <input type="checkbox" checked={approval} onChange={(e) => setApproval(e.target.checked)} />
                  <span>{account ? "New books need a parent's approval" : "New books need my approval"}</span>
                </label>
              </fieldset>

              <fieldset className="adm-rules">
                <legend>One book only</legend>
                {!id ? (
                  <span className="summary-hint">Add them first. Then you can lock them to the book they are playing.</span>
                ) : lock.on ? (
                  <>
                    <p className="fam-locked">Locked to <strong>{lockedTitle}</strong></p>
                    <div className="modal-actions">
                      <button type="button" className="back-btn" disabled={busy} onClick={lockCurrent}>Lock to what they're playing now</button>
                      <button type="button" className="back-btn" disabled={busy} onClick={unlock}>Unlock</button>
                    </div>
                  </>
                ) : (
                  <>
                    <span className="summary-hint">They can only play, pause and resume one book while locked.</span>
                    <button type="button" className="back-btn" disabled={busy} onClick={lockCurrent}>Lock to what they're playing now</button>
                  </>
                )}
              </fieldset>

              <fieldset className="adm-rules">
                <legend>Offline listening</legend>
                <label>
                  <span>Books they can save on a device</span>
                  <select className="select-input" value={!curated && offline === "shelf" ? "all" : offline} onChange={(e) => setOffline(e.target.value as ChildRules["offline"])}>
                    <option value="off">None</option>
                    {curated && <option value="shelf">Their shelf</option>}
                    <option value="picked">Only books I pick</option>
                    <option value="all">Everything they can play</option>
                  </select>
                </label>
                {offline === "picked" && <ShelfEditor slugs={offlinePicked} cards={cards} onChange={setOfflinePicked} />}
                <span className="summary-hint">Offline listening still follows their shelf, story lock, quiet hours and daily limit.</span>
              </fieldset>

              <CastingFields mode={castMode} onMode={setCastMode} devices={castList} chosen={castChosen} onChosen={setCastChosen} devicesUnavailable={castReady === false} />
              {recap !== null && (
                <fieldset className="adm-rules">
                  <legend>Lantern Recap</legend>
                  <label className="adm-check">
                    <input type="checkbox" checked={recap} onChange={(e) => setRecap(e.target.checked)} />
                    <span>Show their year in stories every December</span>
                  </label>
                </fieldset>
              )}
              {account && <VolumeBox volume={volume} onVolume={setVolume} />}
            </div>
          </div>

          <fieldset className="adm-rules">
            <legend>Curated shelf</legend>
            <label className="adm-check">
              <input type="checkbox" checked={curated} onChange={(e) => setCurated(e.target.checked)} />
              <span>Only show the books I pick</span>
            </label>
            {curated && <ShelfEditor slugs={shelf} cards={cards} onChange={setShelf} />}
            {!curated && <span className="summary-hint">The rest of the library stays behind a parent PIN.</span>}
          </fieldset>

          <fieldset className="adm-rules">
            <legend>Player layout</legend>
            <PlayerLayoutEditor layout={layout} onChange={setLayout} who={name.trim() || "this child"} />
          </fieldset>

          <div className="cc-bar child-bar">
            {error && <p className="form-error" role="alert">{error}</p>}
            <div className="cc-bar-act">
              <button type="button" className="back-btn" disabled={busy} onClick={onClose}>Cancel</button>
              <button type="submit" className="primary-btn" disabled={busy}>{child ? "Save changes" : "Add child"}</button>
            </div>
          </div>
        </form>
      )}
    </div>
  );
}
