import { useCallback, useEffect, useRef, useState } from "react";
import { parseHash, samePage, toHash, type Route } from "./route";

export interface NavigateOptions {
  /** Incidental changes (typing, tidying) replace the history entry instead of adding one. */
  replace?: boolean;
  state?: unknown;
}
export type Navigate = (patch: Partial<Route>, options?: NavigateOptions) => void;

/**
 * The address as a route, and the way to change it. All pages share the window's scroll, so another page starts at
 * the top instead of as far down as the last one was.
 */
export function useRouter(): [Route, Navigate] {
  const [route, setRoute] = useState(() => parseHash(location.hash));
  const current = useRef(route);

  const update = useCallback((next: Route) => {
    current.current = next;
    setRoute(next);
  }, []);

  const navigate = useCallback<Navigate>(
    (patch, { replace = false, state } = {}) => {
      const next = { ...current.current, ...patch };
      const hash = toHash(next);
      if (hash !== location.hash) {
        if (replace) history.replaceState(state ?? history.state, "", hash);
        else history.pushState(state ?? null, "", hash);
      }
      if (next.view !== current.current.view) window.scrollTo(0, 0);
      update(next);
    },
    [update],
  );

  useEffect(() => {
    // The browser would put back its own guess before the page has its full height, leaving it part way down.
    history.scrollRestoration = "manual";
    const onChange = () => {
      const next = parseHash(location.hash, current.current);
      if (!samePage(next, current.current)) window.scrollTo(0, 0);
      update(next);
    };
    window.addEventListener("popstate", onChange);
    window.addEventListener("hashchange", onChange);
    return () => {
      window.removeEventListener("popstate", onChange);
      window.removeEventListener("hashchange", onChange);
    };
  }, [update]);

  return [route, navigate];
}
