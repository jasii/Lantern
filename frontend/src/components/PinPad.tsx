import { useEffect, useRef, useState } from "react";
import { Avatar } from "./Avatar";
import type { Profile } from "../lib/profiles";

const MAX_DIGITS = 8; // the server accepts 4 to 8 digits

interface Props {
  profile: Profile;
  /** Returns an error message, or null when the PIN worked. */
  onSubmit: (pin: string) => Promise<string | null>;
  onBack: () => void;
  /** "Open this profile automatically" on this browser. */
  autoChecked: boolean;
  onAutoChange: (on: boolean) => void;
}

/** Big digit buttons for a child's finger; the keyboard's digits, Backspace and Enter work too. */
export function PinPad({ profile, onSubmit, onBack, autoChecked, onAutoChange }: Props) {
  const [pin, setPin] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const latest = useRef({ pin, busy, onSubmit });
  latest.current = { pin, busy, onSubmit };

  const submit = async () => {
    const { pin: value, busy: working, onSubmit: send } = latest.current;
    if (working || value.length < 4) return;
    setBusy(true);
    setError("");
    let message: string | null;
    try {
      message = await send(value);
    } catch {
      message = "Couldn't do that. Try again.";
    }
    if (message) {
      setError(message);
      setPin("");
      setBusy(false);
    }
  };

  // Keyboard and screen-reader users land on the pad, not on the tile that opened it.
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => heading.current?.focus(), []);

  const press = (digit: string) => setPin((p) => (p.length < MAX_DIGITS ? p + digit : p));

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.metaKey || e.ctrlKey || e.altKey) return;
      if (/^[0-9]$/.test(e.key)) setPin((p) => (p.length < MAX_DIGITS ? p + e.key : p));
      else if (e.key === "Backspace") setPin((p) => p.slice(0, -1));
      else if (e.key === "Enter") {
        // A focused button keeps its own Enter.
        if (e.target instanceof HTMLButtonElement) return;
        e.preventDefault();
        void submit();
      } else if (e.key === "Escape") onBack();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onBack]);

  return (
    <>
      <Avatar who={profile} />
      <h1 id="who-title" className="who-title" ref={heading} tabIndex={-1}>Enter your PIN</h1>
      <p className="who-name">{profile.username}</p>
      <div className="pin-dots" role="img" aria-label={`${pin.length} digits entered`}>
        {Array.from({ length: Math.max(4, pin.length) }, (_, i) => (
          <span key={i} className={i < pin.length ? "pin-dot on" : "pin-dot"} />
        ))}
      </div>
      <p className="form-error pin-error" role="alert">{error}</p>
      <div className="pin-pad" role="group" aria-label="PIN pad">
        {["1", "2", "3", "4", "5", "6", "7", "8", "9"].map((d) => (
          <button key={d} type="button" className="pin-key" onClick={() => press(d)}>{d}</button>
        ))}
        <button type="button" className="pin-key pin-key-quiet" aria-label="Delete" onClick={() => setPin((p) => p.slice(0, -1))}>⌫</button>
        <button type="button" className="pin-key" onClick={() => press("0")}>0</button>
        <button type="button" className="pin-key pin-key-go" disabled={busy || pin.length < 4} onClick={() => void submit()}>OK</button>
      </div>
      <label className="who-auto">
        <input type="checkbox" checked={autoChecked} onChange={(e) => onAutoChange(e.target.checked)} />
        <span>Open this profile automatically</span>
      </label>
      <div className="who-quiet">
        <button type="button" className="who-parent" onClick={onBack}>Back</button>
      </div>
    </>
  );
}
