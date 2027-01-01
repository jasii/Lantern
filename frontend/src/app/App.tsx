import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { Login } from "../components/Login";
import { api, setUnauthorizedHandler } from "../lib/api";
import { inviteTokenFromPath } from "../lib/households";
import type { User } from "../lib/types";
import { InvitePage } from "../household/InvitePage";
import { forgetUser, lastUser, rememberUser } from "../offline/lastUser";
import { isNetworkError } from "../offline/reachability";
import { scopeOf } from "../offline/scope";
import { tellSignedOut, tellUser } from "../offline/sw";
import { Shell } from "./Shell";
import { clearLibraryCache } from "./useLibrary";

/** Decides between the sign-in screen and the app. */
export function App() {
  // Invite links are plain paths (/invite/<token>); everything else is a hash route inside the signed-in app.
  const inviteToken = inviteTokenFromPath(window.location.pathname);
  if (inviteToken) return <InvitePage token={inviteToken} />;
  return <MainApp />;
}

function MainApp() {
  const [user, setUser] = useState<User | null | undefined>(undefined);
  // After someone signs out on purpose the picker waits; only a fresh load or an expired session opens the saved profile.
  const [signedOutByHand, setSignedOutByHand] = useState(false);

  const loadUser = useCallback(async () => {
    // With no way to reach the server, the person seen last stays signed in on this device (the cookie decides later).
    const unreachable = () => {
      const remembered = lastUser();
      setUser((prev) => prev ?? remembered ?? null);
    };
    try {
      const res = await api("/api/auth/me");
      if (res.status >= 500) return unreachable();
      const next: User | null = res.ok ? (await res.json()).user : null;
      if (next) rememberUser(next);
      setUser(next);
    } catch (err) {
      if (isNetworkError(err)) unreachable();
      else setUser(null);
    }
  }, []);

  // The service worker keeps one person's library and covers at a time; sign-out clears them.
  // Keyed by account and household, so switching household never shows the other household's books.
  const lastId = useRef<string | null>(null);
  const scope = user ? scopeOf(user) : null;
  // The scope the worker has confirmed; the app waits for it so no request is made before the worker knows whose it is.
  const [told, setTold] = useState<string | null>(null);
  useLayoutEffect(() => {
    const id = scope;
    if (id) {
      if (lastId.current && lastId.current !== id) clearLibraryCache(lastId.current);
      lastId.current = id;
      let live = true;
      tellUser(id).then(() => live && setTold(id));
      return () => {
        live = false;
      };
    }
    setTold(null);
    if (user === null && lastId.current) {
      tellSignedOut(lastId.current);
      clearLibraryCache(lastId.current);
      forgetUser();
      lastId.current = null;
    }
  }, [scope, user === null]);

  // A worker that takes control after the first load needs to be told as well.
  useEffect(() => {
    if (!scope || !("serviceWorker" in navigator)) return;
    const again = () => void tellUser(scope);
    navigator.serviceWorker.addEventListener("controllerchange", again);
    return () => navigator.serviceWorker.removeEventListener("controllerchange", again);
  }, [scope]);

  useEffect(() => {
    setUnauthorizedHandler(() => setUser(null));
    loadUser();
  }, [loadUser]);

  // A parent may change a child's rules while the tab sits open: look again when it comes back into view.
  const signedIn = !!user;
  useEffect(() => {
    if (!signedIn) return;
    const recheck = async () => {
      if (document.visibilityState === "hidden") return;
      try {
        const res = await api("/api/auth/me");
        if (!res.ok) return;
        const next: User = (await res.json()).user;
        setUser((prev) => (prev && JSON.stringify(prev) === JSON.stringify(next) ? prev : next));
      } catch {
        // offline or signed out: the next real request says so
      }
    };
    window.addEventListener("focus", recheck);
    document.addEventListener("visibilitychange", recheck);
    return () => {
      window.removeEventListener("focus", recheck);
      document.removeEventListener("visibilitychange", recheck);
    };
  }, [signedIn]);

  if (user === undefined) return null;
  if (!user) return <Login onSignedIn={() => { setSignedOutByHand(false); return loadUser(); }} autoOpen={!signedOutByHand} />;
  // Keyed by account and household, so nothing from one person's session survives into the next.
  if (told !== scope) return null;
  return <Shell key={scope} user={user} onUserChanged={loadUser} onSignedOut={() => { setSignedOutByHand(true); setUser(null); }} />;
}
