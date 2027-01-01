import { useCallback, useEffect, useRef, useState } from "react";
import { api, httpErrorMessage } from "../lib/api";
import { ADMIN_SUBMISSIONS_URL, type WaitingCard } from "../lib/submissions";

/** How often an open, visible page looks for new cards. */
const EVERY_MS = 2 * 60_000;

export interface WaitingCards {
  /** Null until the server has answered; stays null on a server too old to have the list. */
  list: WaitingCard[] | null;
  problem: string;
  reload: () => Promise<void>;
}

/** The server admin's waiting cards: asked for on a change of page, when the tab comes back, and now and then. */
export function useWaitingCards(enabled: boolean, page: string): WaitingCards {
  const [list, setList] = useState<WaitingCard[] | null>(null);
  const [problem, setProblem] = useState("");
  // Only the newest answer counts, so a slow one cannot bring back a card that was just decided.
  const latest = useRef(0);
  const on = useRef(enabled);
  on.current = enabled;

  const reload = useCallback(async () => {
    if (!on.current) return;
    const mine = ++latest.current;
    try {
      const res = await api(ADMIN_SUBMISSIONS_URL);
      if (res.status === 404 || res.status === 405) return; // an older server
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(httpErrorMessage(res.status, data));
      if (mine !== latest.current) return;
      setList((data as { submissions: WaitingCard[] }).submissions);
      setProblem("");
    } catch (err) {
      if (mine === latest.current) setProblem((err as Error).message);
    }
  }, []);

  useEffect(() => {
    if (enabled) void reload();
  }, [enabled, page, reload]);

  useEffect(() => {
    if (!enabled) return;
    const look = () => {
      if (document.visibilityState !== "hidden") void reload();
    };
    const timer = setInterval(look, EVERY_MS);
    window.addEventListener("focus", look);
    document.addEventListener("visibilitychange", look);
    return () => {
      clearInterval(timer);
      window.removeEventListener("focus", look);
      document.removeEventListener("visibilitychange", look);
    };
  }, [enabled, reload]);

  return { list, problem, reload };
}
