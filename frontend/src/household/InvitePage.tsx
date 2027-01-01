import { useEffect, useRef, useState, type FormEvent } from "react";
import { jsonBody } from "../lib/api";
import { familyPrompt } from "../lib/people";
import { retryAfterText, showProfilesByDefault } from "../lib/profiles";
import type { User } from "../lib/types";
import { chosenPasswordProblem, PASSWORD_HINT } from "../lib/password";
import { safeFetch } from "../offline/reachability";

interface InviteInfo {
  kind: "new_household" | "join_parent";
  householdName: string | null;
  valid: boolean;
  status: "valid" | "used" | "expired";
}

type Loaded = { info: InviteInfo } | { problem: string; retry?: boolean };

/** Plain fetches throughout: a 401 or 4xx here is an answer for this page, not an ended session. */
async function post(url: string, body: unknown): Promise<{ ok: boolean; status: number; data: Record<string, any>; retryAfter: string | null }> {
  const res = await safeFetch(url, { credentials: "same-origin", ...jsonBody("POST", body) });
  return { ok: res.ok, status: res.status, data: await res.json().catch(() => ({})), retryAfter: res.headers.get("Retry-After") };
}

const failure = (r: { status: number; data: Record<string, any>; retryAfter: string | null }, fallback: string): string => {
  if (r.status === 429) return `Too many tries. ${retryAfterText(r.retryAfter)}`;
  if (r.status === 410) return typeof r.data.detail === "string" ? r.data.detail : "This link can't be used any more.";
  const { detail } = r.data;
  if (typeof detail === "string" && detail) return detail;
  const message = (detail as { message?: unknown } | null)?.message;
  return typeof message === "string" && message ? message : fallback;
};

const goHome = () => window.location.assign("/");

/** The page behind a /invite/<token> link: join as a parent, or start a household. */
export function InvitePage({ token }: { token: string }) {
  const [loaded, setLoaded] = useState<Loaded | null>(null);
  // undefined while it loads; null when nobody is signed in.
  const [user, setUser] = useState<User | null | undefined>(undefined);
  const [signingIn, setSigningIn] = useState(false);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [pin, setPin] = useState("");
  const [family, setFamily] = useState("");
  const [askFamily, setAskFamily] = useState(false);
  const familyInput = useRef<HTMLInputElement>(null);
  const [householdName, setHouseholdName] = useState("");

  const loadUser = async () => {
    try {
      const res = await safeFetch("/api/auth/me", { credentials: "same-origin" });
      setUser(res.ok ? (await res.json()).user : null);
    } catch {
      setUser(null);
    }
  };

  const loadInvite = () => {
    void loadUser();
    safeFetch(`/api/invites/${encodeURIComponent(token)}`, { credentials: "same-origin" })
      .then(async (res) => {
        const data = await res.json().catch(() => ({}));
        if (res.status === 404) return setLoaded({ problem: "This link is not valid. Ask for a new one." });
        if (res.status === 429) return setLoaded({ problem: `Too many tries. ${retryAfterText(res.headers.get("Retry-After"))}` });
        if (!res.ok) return setLoaded({ problem: "Couldn't open this link. Try again in a moment." });
        setLoaded({ info: data as InviteInfo });
      })
      .catch((err: Error) => setLoaded({ problem: err.message, retry: true }));
  };

  useEffect(loadInvite, [token]);
  useEffect(() => {
    if (askFamily) familyInput.current?.focus();
  }, [askFamily, signingIn]);

  if (!loaded || user === undefined) return null;

  const shell = (title: string, body: React.ReactNode) => (
    <main className="login-screen">
      <div className="login-card panel">
        <div className="login-brand">
          <img src="/assets/icon.svg" alt="" className="brand-icon" />
          <div>
            <span className="brand-wordmark">Lantern</span>
            <h1>{title}</h1>
          </div>
        </div>
        {body}
      </div>
    </main>
  );

  if ("problem" in loaded) {
    return shell("Invite", (
      <>
        <p role="alert">{loaded.problem}</p>
        {loaded.retry && (
          <button type="button" className="primary-btn full-width" onClick={() => { setLoaded(null); loadInvite(); }}>Try again</button>
        )}
        <button type="button" className="back-btn full-width" onClick={goHome}>Go to Lantern</button>
      </>
    ));
  }

  const { info } = loaded;
  if (!info.valid) {
    return shell("Invite", (
      <>
        <p role="alert">
          {info.status === "used"
            ? "This link has already been used. Ask for a new one."
            : "This link has expired. Ask for a new one."}
        </p>
        <button type="button" className="back-btn full-width" onClick={goHome}>Go to Lantern</button>
      </>
    ));
  }

  const joining = info.kind === "join_parent";
  // A server admin can name the household in the link; then the person only has to make or use an account.
  const preset = !joining && !!info.householdName;
  const asksName = !joining && !preset;
  const heading = joining
    ? `Join ${info.householdName ?? "a family"}`
    : preset
      ? `You're invited to run ${info.householdName}`
      : "Set up your family";

  if (user?.role === "kid") {
    return shell(heading, (
      <>
        <p role="alert">Children can't accept invites. Ask a grown-up to open this link.</p>
        <button type="button" className="back-btn full-width" onClick={goHome}>Go to Lantern</button>
      </>
    ));
  }

  // The session is switched to the household just joined, then the app opens on it.
  const finish = async (household: { id: string }) => {
    const res = await post("/api/auth/household", { id: household.id });
    if (!res.ok) throw new Error(failure(res, "Joined, but couldn't open the family. Open Lantern and pick it from the menu."));
    await showProfilesByDefault();
    goHome();
  };

  const accept = async (body: Record<string, string>, signedIn: boolean) => {
    setError("");
    setBusy(true);
    try {
      const res = await post(`/api/invites/${encodeURIComponent(token)}/accept`, body);
      if (!res.ok) throw new Error(failure(res, "Couldn't use this link. Try again."));
      if (signedIn) await finish(res.data.household);
      else {
        // A new account is signed straight in to its household.
        await showProfilesByDefault();
        goHome();
      }
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  const signIn = async (e: FormEvent) => {
    e.preventDefault();
    setError("");
    setBusy(true);
    try {
      const res = await post("/api/auth/login", askFamily && family.trim() ? { username, password, family: family.trim() } : { username, password });
      const prompt = familyPrompt(res.status, res.data.detail);
      if (prompt) {
        setAskFamily(true);
        setError(prompt.message);
        return;
      }
      if (!res.ok) throw new Error(res.status === 401 ? "Invalid username or password" : failure(res, "Couldn't sign in. Try again."));
      setSigningIn(false);
      setPassword("");
      setFamily("");
      setAskFamily(false);
      await loadUser();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const signOut = async () => {
    await safeFetch("/api/auth/logout", { method: "POST", credentials: "same-origin" }).catch(() => {});
    setUser(null);
  };

  const errorLine = error && <p className="form-error" role="alert">{error}</p>;
  const needsPin = !!user && user.hasParentPin === false;

  if (user) {
    const submit = (e: FormEvent) => {
      e.preventDefault();
      const body: Record<string, string> = {};
      if (asksName) body.household_name = householdName.trim();
      if (needsPin) body.pin = pin;
      void accept(body, true);
    };
    return shell(heading, (
      <form className="stack-form" onSubmit={submit}>
        <p>Signed in as <strong>{user.username}</strong>. <button type="button" className="adm-link" onClick={signOut}>Not you?</button></p>
        {asksName && (
          <label>
            <span>Family name</span>
            <input type="text" required maxLength={60} value={householdName} onChange={(e) => setHouseholdName(e.target.value)} />
          </label>
        )}
        {needsPin && (
          <label>
            <span>Choose a PIN</span>
            <input type="password" inputMode="numeric" pattern="[0-9]*" required minLength={4} maxLength={8} autoComplete="off" title="4 to 8 numbers" value={pin} onChange={(e) => setPin(e.target.value)} />
          </label>
        )}
        {errorLine}
        <button type="submit" className="primary-btn full-width" disabled={busy}>
          {joining ? `Join ${info.householdName ?? "family"}` : preset ? "Use my account" : "Create family"}
        </button>
      </form>
    ));
  }

  if (signingIn) {
    return shell("Sign in first", (
      <form className="stack-form" onSubmit={signIn}>
        <label>
          <span>Username</span>
          <input type="text" required autoCapitalize="none" spellCheck={false} autoComplete="username" value={username} onChange={(e) => (setUsername(e.target.value), setAskFamily(false), setFamily(""))} />
        </label>
        <label>
          <span>Password</span>
          <input type="password" required autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} />
        </label>
        {askFamily && (
          <label>
            <span>Family name</span>
            <input ref={familyInput} type="text" required maxLength={60} autoCapitalize="none" spellCheck={false} autoComplete="off" value={family} onChange={(e) => setFamily(e.target.value)} />
          </label>
        )}
        {errorLine}
        <button type="submit" className="primary-btn full-width" disabled={busy}>Sign in</button>
        <button type="button" className="back-btn full-width" disabled={busy} onClick={() => (setSigningIn(false), setError(""))}>Make a new account instead</button>
      </form>
    ));
  }

  const submitNew = (e: FormEvent) => {
    e.preventDefault();
    const problem = chosenPasswordProblem(password, username);
    if (problem) return setError(problem);
    const body: Record<string, string> = { username: username.trim(), password, pin };
    if (asksName) body.household_name = householdName.trim();
    void accept(body, false);
  };

  return shell(heading, (
    <form className="stack-form" autoComplete="off" onSubmit={submitNew}>
      <p className="adm-sub">
        {joining
          ? `Make your account to join ${info.householdName ?? "this family"} as a parent.`
          : preset
            ? `Make your account to run ${info.householdName}. You will be its owner.`
            : "Make your account and name your family. You will be its owner."}
      </p>
      {asksName && (
        <label>
          <span>Family name</span>
          <input type="text" required maxLength={60} value={householdName} onChange={(e) => setHouseholdName(e.target.value)} />
        </label>
      )}
      <label>
        <span>Your name</span>
        <input type="text" required minLength={2} maxLength={40} autoCapitalize="none" spellCheck={false} autoComplete="username" value={username} onChange={(e) => setUsername(e.target.value)} />
      </label>
      <label>
        <span>Password</span>
        <input type="password" required autoComplete="new-password" aria-describedby="new-password-hint" value={password} onChange={(e) => setPassword(e.target.value)} />
      </label>
      <span className="summary-hint" id="new-password-hint">{PASSWORD_HINT}</span>
      <label>
        <span>PIN (4 to 8 numbers)</span>
        <input type="password" inputMode="numeric" pattern="[0-9]*" required minLength={4} maxLength={8} autoComplete="off" title="4 to 8 numbers" value={pin} onChange={(e) => setPin(e.target.value)} />
      </label>
      {errorLine}
      <button type="submit" className="primary-btn full-width" disabled={busy}>{joining ? "Create account and join" : "Create account"}</button>
      {(joining || preset) && (
        <button type="button" className="back-btn full-width" disabled={busy} onClick={() => (setSigningIn(true), setError(""))}>I already have an account</button>
      )}
    </form>
  ));
}
