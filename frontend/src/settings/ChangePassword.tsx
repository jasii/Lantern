import { useState, type FormEvent } from "react";
import { sendJson } from "../lib/api";
import { passwordProblem, PASSWORD_HINT, PASSWORD_MIN } from "../lib/password";

/** An adult changes their own password; their other devices are signed out, this one stays. */
export function ChangePassword({ username }: { username: string }) {
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [repeat, setRepeat] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [done, setDone] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setDone(false);
    const problem = passwordProblem(current, next, repeat, username);
    if (problem) return setError(problem);
    setError("");
    setBusy(true);
    try {
      await sendJson("/api/auth/password", "POST", { current_password: current, new_password: next, client: null });
      setCurrent("");
      setNext("");
      setRepeat("");
      setDone(true);
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <form className="stack-form password-form" onSubmit={submit} aria-labelledby="password-h">
      <h3 id="password-h" className="account-subhead">Change password</h3>
      <label>
        <span>Current password</span>
        <input type="password" name="current-password" autoComplete="current-password" required value={current} onChange={(e) => setCurrent(e.target.value)} />
      </label>
      <label>
        <span>New password</span>
        <input type="password" name="new-password" autoComplete="new-password" required minLength={PASSWORD_MIN} aria-describedby="password-hint" value={next} onChange={(e) => setNext(e.target.value)} />
      </label>
      <label>
        <span>Repeat new password</span>
        <input type="password" name="repeat-new-password" autoComplete="new-password" required minLength={PASSWORD_MIN} value={repeat} onChange={(e) => setRepeat(e.target.value)} />
      </label>
      <span className="summary-hint" id="password-hint">{PASSWORD_HINT} Changing it signs out your other devices.</span>
      {error && <p className="form-error" role="alert">{error}</p>}
      {done && <p className="password-done" role="status">Password changed. Your other devices were signed out.</p>}
      <button type="submit" className="primary-btn" disabled={busy}>Change password</button>
    </form>
  );
}
