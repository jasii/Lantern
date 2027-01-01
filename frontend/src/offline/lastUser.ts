import type { User } from "../lib/types";

/*
 * The signed-in person as last seen online, so the app can open without a connection. The session cookie is
 * still what counts: this only fills the gap while the server cannot be asked. Cleared on sign-out.
 */

const KEY = "lantern_last_user";

export function rememberUser(user: User) {
  try {
    // Whether listening is closed right now is worked out again from the saved rules, not read from here.
    localStorage.setItem(KEY, JSON.stringify({ ...user, rest: null }));
  } catch {
    // storage full or blocked: offline start-up is simply not available
  }
}

export function lastUser(): User | null {
  try {
    const user = JSON.parse(localStorage.getItem(KEY) || "null");
    return user && typeof user.id === "string" ? (user as User) : null;
  } catch {
    return null;
  }
}

export function forgetUser() {
  try {
    localStorage.removeItem(KEY);
  } catch {
    // nothing to clear
  }
}
