import { useCallback, useEffect, useRef, useState } from "react";

export interface Licenses {
  groups: { title: string; items: { name: string; license: string; url: string; text: number | null }[] }[];
  texts: string[];
}

function Project({ item, texts }: { item: Licenses["groups"][number]["items"][number]; texts: string[] }) {
  const [open, setOpen] = useState(false);
  return (
    <details className="set-group" onToggle={(e) => setOpen(e.currentTarget.open)}>
      <summary>
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m9 6 6 6-6 6" /></svg>
        <div className="set-text">
          <h4>{item.name}</h4>
          <span className="adm-sub">{item.license}</span>
        </div>
      </summary>
      {/* Only while open: all the texts together are too much to keep on the page. */}
      {open && (
        <div className="set-body">
          <a className="set-link" href={item.url} target="_blank" rel="noopener noreferrer" aria-label={`Project page for ${item.name}, opens in a new tab`}>Project page</a>
          {item.text !== null && <div className="lic-text">{texts[item.text]}</div>}
        </div>
      )}
    </details>
  );
}

export function LicensesList({ data }: { data: Licenses }) {
  return (
    <>
      {data.groups.map((group) => (
        <Group key={group.title} group={group} texts={data.texts} />
      ))}
    </>
  );
}

function Group({ group, texts }: { group: Licenses["groups"][number]; texts: string[] }) {
  return (
    <>
      <h3>{group.title}</h3>
      {group.items.map((item) => (
        <Project key={`${item.name} ${item.url}`} item={item} texts={texts} />
      ))}
    </>
  );
}

/** The open source projects Lantern is built with, each with its license. */
export function LicensesDialog({ onClose }: { onClose: () => void }) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [data, setData] = useState<Licenses | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => dialog.current?.showModal(), []);
  const load = useCallback(() => {
    setFailed(false);
    import("./licenses.json").then((m) => setData(m.default), () => setFailed(true));
  }, []);
  useEffect(load, [load]);

  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog lic-dialog"
      aria-labelledby="licenses-title"
      onClose={onClose}
      onClick={(e) => e.target === dialog.current && dialog.current?.close()}
    >
      <h2 id="licenses-title">Open source licenses</h2>
      <p className="summary-hint">Lantern is built with these projects. Thank you to everyone who makes them.</p>
      {data ? (
        <LicensesList data={data} />
      ) : failed ? (
        <>
          <p className="form-error" role="alert">Couldn't load the licenses. Check your connection and try again.</p>
          <button type="button" className="back-btn" onClick={load}>Try again</button>
        </>
      ) : (
        <p className="summary-hint" role="status">Loading…</p>
      )}
      <div className="modal-actions">
        <button type="button" className="back-btn" onClick={() => dialog.current?.close()}>Close</button>
      </div>
    </dialog>
  );
}
