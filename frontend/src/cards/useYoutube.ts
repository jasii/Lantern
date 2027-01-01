import { useCallback, useEffect, useState } from "react";
import { getJson } from "../lib/api";
import { YOUTUBE_STATUS_URL, type YoutubeStatus } from "../lib/youtube";

/** How the YouTube helper stands, asked while `active` and every two seconds while it is busy. Null until known, and on an older server. */
export function useYoutube(active: boolean) {
  const [status, setStatus] = useState<YoutubeStatus | null>(null);

  const load = useCallback(() => {
    getJson<YoutubeStatus>(YOUTUBE_STATUS_URL).then(setStatus, () => undefined);
  }, []);

  useEffect(() => {
    if (active) load();
  }, [active, load]);

  const busy = !!status?.busy;
  useEffect(() => {
    if (!active || !busy) return;
    const timer = setInterval(load, 2000);
    return () => clearInterval(timer);
  }, [active, busy, load]);

  return { status, set: setStatus };
}
