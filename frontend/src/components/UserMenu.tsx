import { useRef, useState } from "react";
import type { View } from "../app/route";
import { kidColor } from "../lib/family";
import { api, jsonBody } from "../lib/api";
import type { NavAccess } from "../lib/households";
import { roleLabel } from "../lib/profiles";
import { TIP_URL } from "../lib/settingsLayout";
import type { User } from "../lib/types";
import { useDismiss } from "../lib/useDismiss";
import { Avatar } from "./Avatar";
import { AdminIcon, CardsIcon, CloseIcon, CoffeeIcon, FamilyIcon, LockFilledIcon, LockIcon, SettingsIcon, SwitchIcon } from "./Icons";

interface Props {
  user: User;
  view: View;
  access: NavAccess;
  /** Cards waiting for the server admin. */
  waiting?: number;
  /** Opens one of the pages below. */
  onOpen: (view: View) => void;
  kidLocked: boolean;
  onToggleLock: () => void;
  /** Set when this browser shows the profile picker: back to it. */
  onSwitch?: () => void;
}

/** The account menu, the same card as in the Android app: who is signed in, the pages they manage, and the lock. */
export function UserMenu({ user, view, access, onOpen, kidLocked, onToggleLock, onSwitch, waiting = 0 }: Props) {
  const [open, setOpen] = useState(false);
  const [supportClosed, setSupportClosed] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const button = useRef<HTMLButtonElement>(null);
  useDismiss(root, open, () => setOpen(false));

  // Locking needs a PIN to unlock with; the server refuses otherwise.
  const noPin = !kidLocked && user.canLock === false;
  const role = user.household ? roleLabel(user.household.role) : user.role === "kid" ? "Child" : "Admin";
  const rows = [
    { target: "settings" as View, label: "Settings", icon: <SettingsIcon />, show: !kidLocked },
    { target: "family" as View, label: "Family", icon: <FamilyIcon />, show: access.family },
    { target: "admin" as View, label: "Admin", icon: <AdminIcon />, show: access.admin },
    { target: "cards" as View, label: "Cards", icon: <CardsIcon />, show: access.cards },
  ].filter((r) => r.show);
  const showSupport = user.role !== "kid" && !kidLocked && !user.supportHidden && !supportClosed;
  // Kept with the account, so it stays hidden on their other devices. If saving fails it is back on the next load.
  const hideSupport = () => {
    setSupportClosed(true);
    button.current?.focus();
    api("/api/me/prefs", jsonBody("PUT", { supportHidden: true })).catch(() => {});
  };
  const run = (action: () => void) => () => {
    setOpen(false);
    action();
  };

  return (
    <div
      className="user-menu"
      ref={root}
      onKeyDown={(e) => {
        if (e.key === "Escape" && open) button.current?.focus();
      }}
    >
      <button
        ref={button}
        type="button"
        className="user-avatar"
        style={{ background: kidColor(user) }}
        aria-label={kidLocked ? "Account menu, locked" : waiting > 0 ? `Account menu, ${waiting} ${waiting === 1 ? "card" : "cards"} waiting` : "Account menu"}
        aria-expanded={open}
        onClick={() => setOpen(!open)}
      >
        <Avatar who={user} size="fill" />
        {!kidLocked && waiting > 0 && (
          <span className="adm-badge user-menu-badge" aria-hidden="true">{waiting}</span>
        )}
        {kidLocked && (
          <span className="lock-badge" aria-hidden="true">
            <LockIcon />
          </span>
        )}
      </button>
      {open && (
        <div className="user-menu-panel">
          <div className="user-menu-head">
            <Avatar who={user} size="sm" />
            <div>
              <strong>{user.username}</strong>
              <span>{role}</span>
            </div>
            {onSwitch && !kidLocked && (
              <button type="button" className="user-menu-switch" aria-label="Switch profile" onClick={run(onSwitch)}>
                <SwitchIcon />
                Switch
              </button>
            )}
          </div>
          {rows.length > 0 && (
            <nav className="user-menu-section" aria-label="Your pages">
              {rows.map((r) => (
                <button key={r.target} type="button" className="user-menu-item" aria-current={view === r.target ? "page" : undefined} onClick={run(() => onOpen(r.target))}>
                  {r.icon}
                  {r.label}
                  {r.target === "cards" && waiting > 0 && <> <span className="adm-badge">{waiting}<span className="sr-only"> waiting</span></span></>}
                </button>
              ))}
            </nav>
          )}
          {user.role !== "kid" && (
            <div className="user-menu-section">
              <button type="button" className="user-menu-item" disabled={noPin} onClick={run(onToggleLock)}>
                <LockFilledIcon />
                {kidLocked ? "Unlock" : noPin ? "Lock (set a PIN first)" : "Lock"}
              </button>
            </div>
          )}
          {showSupport && (
            <div className="user-menu-section">
              <div className="user-menu-support">
                <a className="user-menu-item" href={TIP_URL} target="_blank" rel="noopener noreferrer" aria-label="Support Lantern, opens Ko-fi in a new tab" onClick={() => setOpen(false)}>
                  <CoffeeIcon />
                  Support Lantern
                </a>
                <button type="button" className="user-menu-support-x" aria-label="Hide Support Lantern" onClick={hideSupport}>
                  <CloseIcon />
                </button>
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
