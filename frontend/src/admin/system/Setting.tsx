import { useEffect, useRef, type ReactNode } from "react";

/** One line of settings: a name, a short note, and its control on the right. */
export function SettingRow({ title, note, children }: { title: string; note?: ReactNode; children?: ReactNode }) {
  return (
    <div className="set-row">
      <div className="set-text">
        <h3>{title}</h3>
        {note && <p className="adm-sub">{note}</p>}
      </div>
      {children}
    </div>
  );
}

/** A closed line that shows how a setting stands now and opens to change it. `asked`: a link came here for this one. */
export function SettingGroup({ title, state, asked = false, onOpen, children }: { title: string; state?: ReactNode; asked?: boolean; onOpen?: () => void; children: ReactNode }) {
  const group = useRef<HTMLDetailsElement>(null);
  useEffect(() => {
    if (!asked || !group.current) return;
    group.current.open = true;
    group.current.scrollIntoView({ block: "center" });
    group.current.querySelector("summary")?.focus({ preventScroll: true });
  }, [asked]);
  return (
    <details className="set-group" ref={group} onToggle={(e) => e.currentTarget.open && onOpen?.()}>
      <summary>
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m9 6 6 6-6 6" /></svg>
        <div className="set-text">
          <h3>{title}</h3>
          {/* Keeps its line while the setting loads, so the rows below don't jump. */}
          <span className="adm-sub">{state ?? "\u00a0"}</span>
        </div>
      </summary>
      <div className="set-body">{children}</div>
    </details>
  );
}
