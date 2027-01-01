import { useEffect, useRef, useState, type FormEvent } from "react";
import { jsonBody } from "../lib/api";
import { LoadError } from "./LoadError";
import { loadProfilesChecked, roleLabel, showProfilesByDefault, signInFailureText, type Profile } from "../lib/profiles";
import { familyPrompt } from "../lib/people";
import type { HouseholdRef } from "../lib/types";
import { WhoPicker } from "./WhoPicker";
import { safeFetch } from "../offline/reachability";

interface Props {
  onSignedIn: () => void;
  /** Open the saved profile on its own; off right after someone chose "Switch profile" or signed out. */
  autoOpen?: boolean;
}

export function Login({ onSignedIn, autoOpen = false }: Props) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  // Asked for only after the server says two families have someone with this name and password.
  const [family, setFamily] = useState("");
  const [askFamily, setAskFamily] = useState(false);
  const familyInput = useRef<HTMLInputElement>(null);
  const [error, setError] = useState("");
  // On a home device the profile picker comes first; a password is one tap away.
  const [profiles, setProfiles] = useState<Profile[] | null | undefined>(undefined);
  const [usePassword, setUsePassword] = useState(false);
  // An adult in several households picks one after the password.
  const [households, setHouseholds] = useState<HouseholdRef[] | null>(null);

  const [profilesError, setProfilesError] = useState("");
  const loadWho = () => {
    setProfilesError("");
    loadProfilesChecked().then(({ profiles: found, error: failed }) => {
      setProfiles(found);
      setProfilesError(failed);
    });
  };
  useEffect(loadWho, []);

  useEffect(() => {
    if (askFamily) familyInput.current?.focus();
  }, [askFamily]);

  const changeName = (value: string) => {
    setUsername(value);
    setAskFamily(false);
    setFamily("");
  };

  const finish = async () => {
    await showProfilesByDefault();
    onSignedIn();
  };

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setError("");
    // Plain fetch: a 401 here means a wrong password, not an ended session.
    let res: Response;
    try {
      res = await safeFetch("/api/auth/login", { credentials: "same-origin", ...jsonBody("POST", askFamily && family.trim() ? { username, password, family: family.trim() } : { username, password }) });
    } catch (err) {
      setError((err as Error).message);
      return;
    }
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      const prompt = familyPrompt(res.status, data.detail);
      if (prompt) {
        // Keep the name and password; only the family is missing.
        setAskFamily(true);
        setError(prompt.message);
        familyInput.current?.focus();
        return;
      }
      setError(signInFailureText(res.status, data.detail, res.headers.get("Retry-After")));
      return;
    }
    if (data.needsHousehold && Array.isArray(data.households)) setHouseholds(data.households);
    else await finish();
  };

  const choose = async (household: HouseholdRef) => {
    setError("");
    let res: Response;
    try {
      res = await safeFetch("/api/auth/household", { credentials: "same-origin", ...jsonBody("POST", { id: household.id }) });
    } catch (err) {
      setError((err as Error).message);
      return;
    }
    if (res.ok) await finish();
    else {
      const data = await res.json().catch(() => ({}));
      setError(typeof data.detail === "string" && data.detail ? data.detail : "Couldn't open that family. Try again.");
    }
  };

  if (profiles === undefined) return null;
  if (profilesError && !usePassword) {
    return (
      <main className="login-screen">
        <div className="login-card panel">
          <div className="login-brand">
            <img src="/assets/icon.svg" alt="" className="brand-icon" />
            <div>
              <span className="brand-wordmark">Lantern</span>
              <h1>Who's listening?</h1>
            </div>
          </div>
          <LoadError message={profilesError} onRetry={loadWho} />
          <button type="button" className="who-parent" onClick={() => setUsePassword(true)}>Use a password</button>
        </div>
      </main>
    );
  }
  if (profiles && !usePassword) return <WhoPicker profiles={profiles} autoOpen={autoOpen} onPicked={onSignedIn} onUsePassword={() => setUsePassword(true)} />;

  return (
    <main className="login-screen">
      <div className="login-card panel">
        <div className="login-brand">
          <img src="/assets/icon.svg" alt="" className="brand-icon" />
          <div>
            <span className="brand-wordmark">Lantern</span>
            <h1>{households ? "Which family?" : "Sign In"}</h1>
          </div>
        </div>
        {households ? (
          <div className="login-households">
            {households.map((h) => (
              <button key={h.id} type="button" className="household-choice" onClick={() => choose(h)}>
                <span>{h.name}</span>
                <small>{roleLabel(h.role)}</small>
              </button>
            ))}
            {error && <p className="form-error" role="alert">{error}</p>}
          </div>
        ) : (
          <form className="stack-form" onSubmit={submit}>
            <p className="summary-hint">For adults. Children choose their name on the profile screen.</p>
            <label>
              <span>Username</span>
              <input type="text" autoComplete="username" required value={username} onChange={(e) => changeName(e.target.value)} />
            </label>
            <label>
              <span>Password</span>
              <input type="password" autoComplete="current-password" required value={password} onChange={(e) => setPassword(e.target.value)} />
            </label>
            {askFamily && (
              <label>
                <span>Family name</span>
                <input ref={familyInput} type="text" maxLength={60} autoCapitalize="none" spellCheck={false} autoComplete="off" required value={family} onChange={(e) => setFamily(e.target.value)} />
              </label>
            )}
            {error && <p className="form-error" role="alert">{error}</p>}
            <button type="submit" className="primary-btn full-width">Sign In</button>
            {profiles && (
              <button type="button" className="who-parent" onClick={() => setUsePassword(false)}>Who's listening?</button>
            )}
          </form>
        )}
      </div>
    </main>
  );
}
