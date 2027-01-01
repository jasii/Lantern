import { useEffect, useState } from "react";
import { jsonBody } from "../lib/api";
import { Avatar } from "./Avatar";
import { LockFilledIcon } from "./Icons";
import { getAutoProfile, pinFailureText, roleLabel, setAutoProfile, type Profile } from "../lib/profiles";
import { PinPad } from "./PinPad";
import { safeFetch } from "../offline/reachability";

interface Props {
  profiles: Profile[];
  onPicked: () => void;
  /** Shown so an adult can still use a password. */
  onUsePassword?: () => void;
  /** Go straight to the saved profile's PIN pad (off after "Switch profile"). */
  autoOpen?: boolean;
}

/** Plain fetches throughout: a 401 here must not look like an ended session. */
export function WhoPicker({ profiles, onPicked, onUsePassword, autoOpen = false }: Props) {
  const autoId = autoOpen ? getAutoProfile() : null;
  const autoProfile = profiles.find((p) => p.id === autoId) ?? null;
  const [pinFor, setPinFor] = useState<Profile | null>(autoProfile?.hasPin ? autoProfile : null);
  const [autoChecked, setAutoChecked] = useState(() => !!pinFor && getAutoProfile() === pinFor.id);
  const [error, setError] = useState("");

  /** Returns an error message, or null once the switch worked. */
  const enter = async (profile: Profile, pin?: string): Promise<string | null> => {
    let res: Response;
    try {
      res = await safeFetch("/api/auth/switch", { credentials: "same-origin", ...jsonBody("POST", { user_id: profile.id, ...(pin ? { pin } : {}) }) });
    } catch (err) {
      return (err as Error).message;
    }
    if (res.ok) {
      if (pin) {
        if (autoChecked) setAutoProfile(profile.id);
        else if (getAutoProfile() === profile.id) setAutoProfile(null);
      }
      onPicked();
      return null;
    }
    const detail = (await res.json().catch(() => ({}))).detail;
    return pinFailureText(res.status, detail, res.headers.get("Retry-After"));
  };

  const pick = async (profile: Profile) => {
    setError("");
    if (profile.hasPin) {
      setAutoChecked(getAutoProfile() === profile.id);
      setPinFor(profile);
      return;
    }
    const message = await enter(profile);
    if (message) setError(message);
  };

  // A saved profile that is gone (or no longer in this household) is forgotten; one without a PIN opens straight away.
  useEffect(() => {
    if (!autoId) return;
    if (!autoProfile) setAutoProfile(null);
    else if (!autoProfile.hasPin) void pick(autoProfile);
  }, []);

  if (pinFor) {
    return (
      <main className="who-screen" aria-labelledby="who-title">
        <PinPad
          profile={pinFor}
          autoChecked={autoChecked}
          onAutoChange={setAutoChecked}
          onSubmit={(pin) => enter(pinFor, pin)}
          onBack={() => setPinFor(null)}
        />
      </main>
    );
  }

  return (
    <main className="who-screen" aria-labelledby="who-title">
      <h1 id="who-title" className="who-title">Who's listening?</h1>
      {error && <p className="form-error" role="alert">{error}</p>}
      {profiles.length === 0 && <p className="summary-hint">Nobody here yet. An adult can sign in with a password to add people.</p>}
      <div className="who-grid">
        {profiles.map((p) => (
          <button key={p.id} type="button" className="who-kid" onClick={() => pick(p)}>
            <Avatar who={p} />
            <span className="who-name-row">
              <span className="who-name">{p.username}</span>
              {p.hasPin && <span className="who-lock"><LockFilledIcon /><span className="sr-only">, locked with a PIN</span></span>}
            </span>
            {p.role !== "kid" && <span className="who-role">{roleLabel(p.role)}</span>}
          </button>
        ))}
      </div>
      {onUsePassword && (
        <div className="who-quiet">
          <button type="button" className="who-parent" onClick={onUsePassword}>Use a password</button>
        </div>
      )}
    </main>
  );
}
