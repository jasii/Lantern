import { createContext, useCallback, useContext, useEffect, useState } from "react";
import { getJson } from "../lib/api";

/** Answers kept by URL, so a tab opened again shows its last ones at once while it asks for fresh ones. */
export const LoadCache = createContext<Map<string, unknown> | null>(null);

/**
 * Loads a URL and reloads when it changes or `reload` is called. Old data stays
 * on screen meanwhile, and late replies to earlier URLs are dropped.
 * Pass null to hold off. Errors go to the admin banner.
 */
export function useLoad<T>(url: string | null, onError: (message: string) => void) {
  const cache = useContext(LoadCache);
  const [result, setResult] = useState<{ url: string; data: T } | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const [version, setVersion] = useState(0);

  useEffect(() => {
    if (!url) return;
    let stale = false;
    onError("");
    setFailed(null);
    getJson<T>(url).then(
      (data) => {
        if (stale) return;
        cache?.set(url, data);
        setResult({ url, data });
      },
      (err: Error) => {
        if (stale) return;
        setFailed(url);
        onError(err.message);
      },
    );
    return () => {
      stale = true;
    };
  }, [url, version, onError, cache]);

  const reload = useCallback(() => setVersion((v) => v + 1), []);
  const shown = url && result?.url !== url && cache?.has(url) ? { url, data: cache.get(url) as T } : result;
  return {
    data: shown?.data,
    url: shown?.url,
    /** Nothing to show yet, and no error either. */
    loading: url !== null && !shown && failed !== url,
    reload,
  };
}
