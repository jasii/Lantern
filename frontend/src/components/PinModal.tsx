import { useState, type FormEvent } from "react";
import { api, jsonBody } from "../lib/api";
import { unlockWithBiometrics } from "../lib/webauthn";

interface Props {
  canUseBiometrics: boolean;
  onClose: () => void;
  onUnlocked: () => void;
  /** Replaces the unlock check: returns an error message, or null when the PIN worked. */
  verify?: (pin: string, name: string) => Promise<string | null>;
  title?: string;
  hint?: string;
  submitLabel?: string;
  /** Also asks for a name, e.g. for a device. */
  askName?: { label: string; initial: string };
}

export function PinModal({ canUseBiometrics, onClose, onUnlocked, verify, title, hint, submitLabel, askName }: Props) {
  const [pin, setPin] = useState("");
  const [name, setName] = useState(askName?.initial ?? "");
  const [error, setError] = useState("");

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setError("");
    try {
      if (verify) {
        const message = await verify(pin, name);
        if (message) setError(message);
        else onUnlocked();
        return;
      }
      const res = await api("/api/auth/verify-pin", jsonBody("POST", { pin }));
      if (res.ok) onUnlocked();
      else setError("Incorrect Parent PIN");
    } catch (err) {
      setError((err as Error).message);
    }
  };

  const biometrics = async () => {
    try {
      if (await unlockWithBiometrics()) onUnlocked();
    } catch (err) {
      setError(`Biometric unlock failed: ${(err as Error).message}`);
    }
  };

  return (
    <div className="modal-backdrop">
      <div className="modal-card panel">
        <h2>{title ?? "Parent Unlock"}</h2>
        <p className="summary-hint">{hint ?? "Enter Parent PIN or use biometrics to unlock controls."}</p>
        <form className="stack-form" onSubmit={submit}>
          {askName && (
            <label>
              <span>{askName.label}</span>
              <input type="text" maxLength={60} required value={name} onChange={(e) => setName(e.target.value)} />
            </label>
          )}
          <input type="password" inputMode="numeric" pattern="[0-9]*" placeholder="Enter PIN" aria-label="PIN" autoComplete="off" required autoFocus value={pin} onChange={(e) => setPin(e.target.value)} />
          {error && <p className="form-error">{error}</p>}
          <div className="modal-actions">
            <button type="button" className="back-btn" onClick={onClose}>Cancel</button>
            <button type="submit" className="primary-btn">{submitLabel ?? "Unlock"}</button>
          </div>
        </form>
        {canUseBiometrics && (
          <button type="button" className="bio-btn" onClick={biometrics}>Unlock with Biometrics</button>
        )}
      </div>
    </div>
  );
}
