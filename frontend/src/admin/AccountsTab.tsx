import { Fragment, useEffect, useRef, useState } from "react";
import { InviteLinks, readTokens } from "../household/InviteLinks";
import type { AdminHousehold, InviteRow } from "../household/types";
import { getJson } from "../lib/api";
import { familyOf, groupByFamily, roleInFamily } from "../lib/familyGroups";
import { expiresText, inviteUrl, unnamedInvites, waitingForOwner } from "../lib/households";
import { rulesSummary } from "../lib/rest";
import type { User } from "../lib/types";
import { Avatar, PersonLink, Table } from "./bits";
import { useAdmin } from "./context";
import { ago, count, day, duration } from "./format";
import { FamilyDialogs, type FamilyDialog } from "./FamilyDialogs";
import type { Account } from "./types";

const SORTS = {
  username: (a: Account, b: Account) => a.username.localeCompare(b.username),
  created_at: (a: Account, b: Account) => b.created_at - a.created_at,
  lastSeenAt: (a: Account, b: Account) => (b.lastSeenAt || 0) - (a.lastSeenAt || 0),
  listenSec: (a: Account, b: Account) => (b.listenSec || 0) - (a.listenSec || 0),
};
type SortKey = keyof typeof SORTS;

/** The family to open: its name and someone in it. */
export interface FamilyTarget {
  name: string;
  personId: string;
}

interface Props {
  active: boolean;
  accounts?: Account[];
  /** Goes up after any change to an account or family; the families reload with it. */
  revision: number;
  me: User;
  /** Set by a family link elsewhere in Admin: that family opens and scrolls into view. */
  target?: FamilyTarget | null;
  onAdd: (button: HTMLElement) => void;
  /** Gets the pressed button too, to put the focus back on it later. */
  onEdit: (account: Account, button: HTMLElement) => void;
  /** Opens the page with the cards a family is given. */
  onSharing: (familyId: string, button: HTMLElement) => void;
  onChanged: () => void;
  onError: (message: string) => void;
}

// A stable function, so the invite list below doesn't reload on every render.
const unnamedOnly = (invites: InviteRow[]) => unnamedInvites(invites);

/** Every account on the server under its family, with the families' own settings. */
export function AccountsTab({ active, accounts, revision, me, target, onAdd, onEdit, onSharing, onChanged, onError }: Props) {
  const { openPerson } = useAdmin();
  const [households, setHouseholds] = useState<AdminHousehold[] | null>(null);
  const [waiting, setWaiting] = useState<InviteRow[]>([]);
  const [dialog, setDialog] = useState<FamilyDialog | null>(null);
  const [copied, setCopied] = useState("");

  useEffect(() => {
    if (!active) return;
    let stale = false;
    Promise.all([
      getJson<{ households: AdminHousehold[] }>("/api/admin/households"),
      getJson<{ invites: InviteRow[] }>("/api/admin/household-invites"),
    ]).then(
      ([list, invites]) => {
        if (stale) return;
        setHouseholds(list.households);
        setWaiting(waitingForOwner(invites.invites));
      },
      (err: Error) => {
        if (stale) return;
        // The accounts still show, just without their families.
        setHouseholds((h) => h ?? []);
        onError(err.message);
      },
    );
    return () => {
      stale = true;
    };
  }, [active, revision, onError]);

  const copyWaiting = async (id: string) => {
    try {
      await navigator.clipboard.writeText(inviteUrl(location.origin, readTokens()[id]));
      setCopied(id);
      setTimeout(() => setCopied((c) => (c === id ? "" : c)), 2500);
    } catch {
      onError("Couldn't copy the link.");
    }
  };

  const [sort, setSort] = useState<SortKey>("lastSeenAt");

  // Families start closed; this holds the ones opened since the page loaded.
  const [open, setOpen] = useState<ReadonlySet<string>>(new Set());
  const toggle = (key: string) =>
    setOpen((was) => {
      const next = new Set(was);
      if (!next.delete(key)) next.add(key);
      return next;
    });

  const reached = useRef<FamilyTarget | null>(null);
  const table = useRef<HTMLElement>(null);
  useEffect(() => {
    if (!active || !target || reached.current === target || !accounts || !households) return;
    const family = familyOf(households, accounts, target.name, target.personId);
    if (!family) return;
    reached.current = target;
    setOpen((was) => new Set(was).add(family.id));
    const toggle = table.current?.querySelector<HTMLElement>(`[data-family="${CSS.escape(family.id)}"]`);
    toggle?.focus({ preventScroll: true });
    // After the family's accounts are drawn, so a family at the end can still reach the top.
    requestAnimationFrame(() => toggle?.scrollIntoView({ block: "start" }));
  }, [active, target, accounts, households]);

  const head = (key: SortKey, label: string, className = "") => (
    <th scope="col" className={className} aria-sort={sort !== key ? undefined : key === "username" ? "ascending" : "descending"}>
      <button type="button" className={`adm-sort${sort === key ? " active" : ""}`} onClick={() => setSort(key)}>{label}</button>
    </th>
  );
  // Shown above the accounts of each open family, as they say nothing about a closed one.
  const titles = (
    <tr className="adm-titles">
      {head("username", "Account")}
      {head("lastSeenAt", "Last seen")}
      {head("listenSec", "Listening", "adm-num adm-opt")}
      <th scope="col" className="adm-opt adm-narrow-hide">Apps used</th>
      {head("created_at", "Added", "adm-opt adm-narrow-hide")}
      <th scope="col" className="adm-opt">PIN, volume and rules</th>
      <th scope="col"><span className="sr-only">Actions</span></th>
    </tr>
  );
  const none = (text: string) => <span className="adm-muted">{text}</span>;

  const row = (u: Account, familyId?: string) => (
    <tr key={`${familyId ?? ""}:${u.id}`} className="adm-click" onClick={() => openPerson(u.id)}>
      <td>
        <div className="adm-person">
          <Avatar name={u.username} avatarUrl={u.avatarUrl} />
          <div>
            <strong><PersonLink id={u.id} name={u.username} />{u.id === me.id && " (you)"}</strong>
            <span className="adm-sub">
              {roleInFamily(u, familyId)}
              {!u.is_active && <span className="adm-flag">Can't sign in</span>}
              {!!u.failedLogins7d && (
                <span className="adm-flag" title="Failed sign-ins in the last 7 days">{count(u.failedLogins7d, "failed sign-in")}</span>
              )}
            </span>
          </div>
        </div>
      </td>
      <td>
        {u.lastSeenAt == null && u.plays == null ? <span className="adm-muted">Private</span> : u.lastSeenAt ? <span title={new Date(u.lastSeenAt * 1000).toLocaleString()}>{ago(u.lastSeenAt)}</span> : none("Never")}
        {(u.lastSeenApp || u.lastSeenIp) && <span className="adm-sub">{[u.lastSeenApp, u.lastSeenIp].filter(Boolean).join(" · ")}</span>}
      </td>
      <td className="adm-num adm-opt">
        {u.plays == null ? <span className="adm-muted">Private</span> : u.plays ? <>{duration(u.listenSec || 0)}<span className="adm-sub">{count(u.plays, "play")}</span></> : none("None")}
      </td>
      <td className="adm-opt adm-narrow-hide">{u.apps == null ? <span className="adm-muted">Private</span> : u.apps.length ? u.apps.join(", ") : none("None")}</td>
      <td className="adm-opt adm-narrow-hide">{day(u.created_at)}</td>
      <td className="adm-opt">
        {u.has_pin ? "PIN set" : none("No PIN")}
        <span className="adm-sub">Max {u.max_volume}%</span>
        {u.role === "kid" && rulesSummary(u).map((line) => <span key={line} className="adm-sub">{line}</span>)}
      </td>
      <td className="adm-num">
        <button type="button" className="back-btn" aria-label={`Edit ${u.username}`} onClick={(e) => (e.stopPropagation(), onEdit(u, e.currentTarget))}>Edit</button>
      </td>
    </tr>
  );

  return (
    <div className="adm-stack">
      <section className="panel adm-accounts" ref={table}>
        <div className="panel-header panel-header-stack">
          <h2>Accounts</h2>
          <div className="fam-group-tools">
            <button type="button" className="back-btn" onClick={() => setDialog({ kind: "create" })}>Create a family</button>
            <button type="button" className="primary-btn" onClick={(e) => onAdd(e.currentTarget)}>Add account</button>
          </div>
        </div>
        {accounts && households && (
          <Table>
            {waiting.map((i) => (
              <tr key={i.id} className="fam-group">
                <th scope="colgroup" colSpan={7}>
                  <div className="fam-group-head">
                    <div>
                      <strong>{i.householdName}</strong>
                      <span className="adm-sub">Waiting for owner · {expiresText(i.expiresAt)}</span>
                    </div>
                    <div className="fam-row-actions">
                      {readTokens()[i.id] && (
                        <button type="button" className="back-btn" onClick={() => copyWaiting(i.id)}>{copied === i.id ? "Copied" : "Copy link"}</button>
                      )}
                      <button type="button" className="danger-btn" onClick={() => setDialog({ kind: "revoke", invite: i })}>Revoke</button>
                    </div>
                  </div>
                </th>
              </tr>
            ))}
            {groupByFamily(households, [...accounts].sort(SORTS[sort])).map(({ family, accounts: members }) => {
              const key = family?.id ?? "none";
              // Without any families there is no header to open, so the accounts just show.
              const hasHeader = !!family || households.length > 0;
              const expanded = !hasHeader || open.has(key);
              return (
                <Fragment key={key}>
                  {hasHeader && (
                    <tr className="fam-group">
                      <th scope="colgroup" colSpan={7}>
                        <div className="fam-group-head">
                          <button type="button" className="fam-toggle" data-family={key} aria-expanded={expanded} onClick={() => toggle(key)}>
                            <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m9 6 6 6-6 6" /></svg>
                            <span>
                              <strong>{family ? family.name : "Not in a family"}</strong>
                              <span className="adm-sub">
                                {family
                                  ? `${count(family.adults, "adult")} · ${count(family.children, "child", "children")}${family.ownerUsername ? "" : " · No owner"}`
                                  : count(members.length, "account")}
                              </span>
                            </span>
                          </button>
                          {family && (
                            <div className="fam-row-actions" role="group" aria-label={family.name}>
                              <button type="button" className="back-btn" onClick={(e) => onSharing(family.id, e.currentTarget)}>Sharing</button>
                              <button type="button" className="back-btn" onClick={() => setDialog({ kind: "rename", household: family })}>Rename</button>
                              <button type="button" className="back-btn" onClick={() => setDialog({ kind: "owner", household: family })}>Change owner</button>
                              <button type="button" className="danger-btn" onClick={() => setDialog({ kind: "delete", household: family })}>Delete</button>
                            </div>
                          )}
                        </div>
                      </th>
                    </tr>
                  )}
                  {expanded && members.length > 0 && titles}
                  {expanded && members.map((u) => row(u, family?.id))}
                </Fragment>
              );
            })}
          </Table>
        )}
      </section>
      {active && (
        <InviteLinks
          listUrl="/api/admin/household-invites"
          createUrl="/api/admin/household-invites"
          revokeUrl={(id) => `/api/admin/household-invites/${id}`}
          createLabel="New family link"
          only={unnamedOnly}
          hint="Send this to someone who should run their own family. They pick a username, password and PIN, name the family and become its owner."
          onError={onError}
        />
      )}
      <FamilyDialogs
        dialog={dialog}
        onClose={() => setDialog(null)}
        onDone={() => {
          setDialog(null);
          onChanged();
        }}
      />
    </div>
  );
}
