import { Fragment, type ReactNode } from "react";
import { Glyphs } from "../components/Avatar";
import { kidGlyph } from "../lib/family";
import { familyText } from "../lib/people";
import { useAdmin } from "./context";
import type { Picture } from "./types";

export const Empty = ({ children }: { children: ReactNode }) => <p className="adm-empty">{children}</p>;

export const Panel = ({ title, className = "", children }: { title: string; className?: string; children: ReactNode }) => (
  <section className={`panel ${className}`}>
    <h2 className="adm-title">{title}</h2>
    {children}
  </section>
);

export const Cover = ({ url }: { url?: string }) =>
  url ? <img className="adm-cover" src={url} alt="" loading="lazy" /> : <span className="adm-cover adm-cover-blank" aria-hidden="true" />;

export const Avatar = ({ name, avatar, avatarUrl }: { name: string } & Picture) => (
  <span className="adm-avatar" aria-hidden="true">
    {avatarUrl ? <img className="avatar-img" src={avatarUrl} alt="" loading="lazy" /> : <Glyphs text={kidGlyph({ username: name || "?", avatar })} />}
  </span>
);

export function CardLink({ slug, title }: { slug: string; title: string }) {
  const { openCard } = useAdmin();
  return (
    <button type="button" className="adm-link" onClick={(e) => (e.stopPropagation(), openCard(slug))}>{title}</button>
  );
}

export function PersonLink({ id, name }: { id: string; name: string }) {
  const { openPerson } = useAdmin();
  return (
    <button type="button" className="adm-link" onClick={(e) => (e.stopPropagation(), openPerson(id))}>{name}</button>
  );
}

/** The families a person is in, each opening that family under Accounts. */
export function FamilyLinks({ families, personId }: { families?: string[] | null; personId: string }) {
  const { openFamily } = useAdmin();
  if (!openFamily || !Array.isArray(families)) return familyText(families);
  return families.filter(Boolean).map((name, i) => (
    <Fragment key={`${name}-${i}`}>
      {i > 0 && ", "}
      <button type="button" className="fam-link" onClick={(e) => (e.stopPropagation(), openFamily(name, personId))}>{name}</button>
    </Fragment>
  ));
}

export const Tiles = ({ items }: { items: [label: string, value: string, note: string][] }) => (
  <dl className="adm-tiles">
    {items.map(([label, value, note]) => (
      <div key={label}>
        <dt>{label}</dt>
        <dd>{value}</dd>
        {note && <dd className="adm-tile-note">{note}</dd>}
      </div>
    ))}
  </dl>
);

export const Meters = ({ rows }: { rows: { label: string; value: number; text: string; hint?: string }[] }) => {
  const max = Math.max(...rows.map((r) => r.value), 0);
  return (
    <div className="adm-meters">
      {rows.map((r) => (
        <div className="adm-meter" key={r.label}>
          <div className="adm-meter-text">
            <span>{r.label} {r.hint && <small>{r.hint}</small>}</span>
            <b>{r.text}</b>
          </div>
          <div className="adm-bar">
            <i style={{ width: `${max ? (r.value / max) * 100 : 0}%` }} />
          </div>
        </div>
      ))}
    </div>
  );
};

export const Table = ({ className = "", head, children }: { className?: string; head?: ReactNode; children: ReactNode }) => (
  <div className="adm-table-wrap">
    <table className={`adm-table ${className}`}>
      {head && <thead><tr>{head}</tr></thead>}
      <tbody>{children}</tbody>
    </table>
  </div>
);

export function ServerPager({ page, pages, onChange }: { page: number; pages: number; onChange: (page: number) => void }) {
  if (pages <= 1) return null;
  return (
    <div className="pager">
      <button type="button" className="pager-btn" disabled={page <= 1} aria-label="Previous page" onClick={() => onChange(page - 1)}>‹</button>
      <span className="pager-info">Page {page} of {pages}</span>
      <button type="button" className="pager-btn" disabled={page >= pages} aria-label="Next page" onClick={() => onChange(page + 1)}>›</button>
    </div>
  );
}
