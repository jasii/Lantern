import { useRef, useState, type FormEvent, type KeyboardEvent } from "react";
import { Panel } from "../admin/bits";
import { sendJson } from "../lib/api";
import type { User } from "../lib/types";
import { isNewName, RenameWarning } from "./RenameWarning";

/** Owner only: the family's name, changed in place. */
export function FamilyNamePanel({ user, onUserChanged }: { user: User; onUserChanged: () => Promise<void> }) {
  const name = user.household?.name || "Family";
  const [value, setValue] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const editButton = useRef<HTMLButtonElement>(null);

  const close = () => {
    setValue(null);
    setError("");
    // The button is back after this render; without this the keyboard focus falls to the page.
    requestAnimationFrame(() => editButton.current?.focus());
  };

  const save = async (e: FormEvent) => {
    e.preventDefault();
    const next = (value ?? "").trim();
    if (!next || busy) return;
    if (next === name) return close();
    setBusy(true);
    setError("");
    try {
      await sendJson("/api/household", "PATCH", { name: next });
      await onUserChanged();
      close();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Panel title="Family name">
      {value !== null ? (
        <form className="fam-name" onSubmit={save} onKeyDown={(e: KeyboardEvent) => e.key === "Escape" && !busy && close()}>
          <input
            type="text"
            aria-label="Family name"
            aria-invalid={error ? true : undefined}
            aria-describedby={error ? "fam-name-error" : undefined}
            autoFocus
            required
            maxLength={60}
            value={value}
            onFocus={(e) => e.currentTarget.select()}
            onChange={(e) => setValue(e.target.value)}
          />
          <button type="submit" className="primary-btn" disabled={busy || !value.trim()}>{busy ? "Saving…" : "Save"}</button>
          <button type="button" className="back-btn" disabled={busy} onClick={close}>Cancel</button>
          {isNewName(name, value) && <RenameWarning of="family" />}
          {error && <p className="form-error" id="fam-name-error" role="alert">{error}</p>}
        </form>
      ) : (
        <div className="fam-name">
          <strong>{name}</strong>
          <button type="button" className="back-btn" aria-label="Edit family name" ref={editButton} onClick={() => setValue(name)}>Edit</button>
        </div>
      )}
    </Panel>
  );
}
