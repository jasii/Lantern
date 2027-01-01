import { useState } from "react";
import { PASSWORD_HINT } from "../lib/password";
import type { Account } from "./types";

interface SignInProps {
  /** Null while adding an account. */
  account: Account | null;
  /** Their own account: its role and sign-in can't be changed here. */
  self?: boolean;
  busy: boolean;
  password: string;
  onPassword: (password: string) => void;
  role: Account["role"];
  onRole: (role: Account["role"]) => void;
  active: boolean;
  onActive: (active: boolean) => void;
}

/** Server admin only: an account's password and role, and whether it can sign in. */
export function SignInBox({ account, self = false, busy, password, onPassword, role, onRole, active, onActive }: SignInProps) {
  const [reveal, setReveal] = useState(false);
  return (
    <fieldset className="adm-rules">
      <legend>Sign-in and role</legend>
      {self ? (
        <p className="summary-hint adm-note">
          Change your own password in <a href="#/settings">Settings</a>, where you confirm the current one.
        </p>
      ) : (
        <div className="account-password">
          <label htmlFor="account-password">{account ? "New password" : "Password"}</label>
          <div className="adm-reveal">
            <input id="account-password" type={reveal ? "text" : "password"} autoComplete="new-password" aria-describedby="account-password-hint" required={!account} placeholder={account ? "Leave blank to keep the current one" : ""} value={password} onChange={(e) => onPassword(e.target.value)} />
            <button type="button" className="back-btn" disabled={busy} onClick={() => setReveal(!reveal)}>{reveal ? "Hide" : "Show"}</button>
          </div>
          <span className="summary-hint" id="account-password-hint">{PASSWORD_HINT}</span>
        </div>
      )}
      <label>
        <span>Role</span>
        <select className="select-input" disabled={self} value={role} onChange={(e) => onRole(e.target.value as Account["role"])}>
          <option value="kid">Child</option>
          {account?.role === "parent" && <option value="parent">Parent</option>}
          <option value="admin">Admin</option>
        </select>
      </label>
      {role === "admin" && !self && <span className="summary-hint">Admins run this server and can change every family and account.</span>}
      {account && (
        <label className="adm-check">
          <input type="checkbox" disabled={self} checked={active} onChange={(e) => onActive(e.target.checked)} />
          <span>Can sign in</span>
        </label>
      )}
      {self && <span className="summary-hint">This is your account, so its role and sign-in can't be changed here.</span>}
    </fieldset>
  );
}

/** Server admin only: how loud an account may play. */
export function VolumeBox({ volume, onVolume }: { volume: number; onVolume: (volume: number) => void }) {
  return (
    <fieldset className="adm-rules">
      <legend>Volume</legend>
      <label>
        <span>Max volume: <output>{volume}%</output></span>
        <input type="range" min={10} max={100} step={5} value={volume} onChange={(e) => onVolume(Number(e.target.value))} />
      </label>
    </fieldset>
  );
}
