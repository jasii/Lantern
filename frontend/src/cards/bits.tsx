import { useEffect, useRef, type ReactNode } from "react";

/** The way back to the page before this one. */
export function BackLink({ label, onClick }: { label: string; onClick: () => void }) {
  return (
    <button type="button" className="cc-back" onClick={onClick}>
      <span aria-hidden="true">‹</span> {label}
    </button>
  );
}

/**
 * A page's heading: the title in the display face, and a line saying what it is for. The tabs above lead to every
 * page, so only a step inside one (a podcast's episodes) has a way `back`.
 */
export function PageHead({ back, title, children }: { back?: { label: string; onClick: () => void }; title: string; children?: ReactNode }) {
  return (
    <header className="cc-head">
      {back && <BackLink {...back} />}
      <h2 className="cc-title">{title}</h2>
      {children && <p className="cc-lede">{children}</p>}
    </header>
  );
}

interface SwitchProps {
  checked: boolean;
  onChange: (next: boolean) => void;
  label: string;
  hint?: string;
  disabled?: boolean;
  /** Shown before the name, where the rows around it have an icon too. */
  icon?: ReactNode;
}

/** An on/off setting: a switch button with its name and a line of help. */
export function Switch({ checked, onChange, label, hint, disabled, icon }: SwitchProps) {
  return (
    <button type="button" role="switch" aria-checked={checked} className="cc-switch" disabled={disabled} onClick={() => onChange(!checked)}>
      {icon}
      <span className="cc-switch-text">
        <span className="cc-switch-label">{label}</span>
        {hint && <span className="cc-hint">{hint}</span>}
      </span>
      <span className="toggle-track" aria-hidden="true" />
    </button>
  );
}

export function ProgressBar({ percent, label, valueText }: { percent: number; label: string; valueText?: string }) {
  return (
    <div className="cc-progress" role="progressbar" aria-label={label} aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent} aria-valuetext={valueText}>
      <i style={{ width: `${percent}%` }} />
    </div>
  );
}

interface ConfirmProps {
  title: string;
  children: ReactNode;
  confirm: string;
  cancel: string;
  busy?: boolean;
  onConfirm: () => void;
  onCancel: () => void;
}

/** A small dialog that asks before something is thrown away. The safe button has the focus. */
export function ConfirmDialog({ title, children, confirm, cancel, busy = false, onConfirm, onCancel }: ConfirmProps) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => ref.current?.showModal(), []);
  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="cc-confirm-title" onClose={(e) => {
      // Asked from inside another dialog, closing this one must not close that one.
      e.stopPropagation();
      onCancel();
    }}>
      <h2 id="cc-confirm-title">{title}</h2>
      <div className="stack-form">
        <p className="adm-sub">{children}</p>
        <div className="modal-actions">
          <button type="button" className="back-btn" autoFocus disabled={busy} onClick={() => ref.current?.close()}>{cancel}</button>
          <button type="button" className="danger-btn" disabled={busy} onClick={onConfirm}>{busy ? "Working…" : confirm}</button>
        </div>
      </div>
    </dialog>
  );
}
