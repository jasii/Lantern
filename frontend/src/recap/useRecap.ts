import { useCallback, useEffect, useRef, useState } from "react";
import type { Navigate } from "../app/useRouter";
import { getJson, jsonBody } from "../lib/api";

export interface RecapStatus {
  show: boolean;
  year: number;
  inSeason: boolean;
  /** False while the server admin has the Recap off or the AI isn't set up: nobody can turn it on then. */
  available: boolean;
  enabled: boolean;
  eligible: boolean;
  dismissed: boolean;
}

export interface Slide {
  id: string;
  title: string;
  big: string | number;
  sub: string;
  line: string;
  books?: { title: string; author?: string; cover?: string; minutes: number }[];
  facts?: string[];
}

const preview = () => (new URLSearchParams(location.search).get("recapPreview") === "1" ? "?preview=1" : "");

/** The yearly listening summary: pill, account menu items, toast and the open viewer. */
export function useRecap(wanted: boolean, navigate: Navigate) {
  const [status, setStatus] = useState<RecapStatus | null>(null);
  const [slides, setSlides] = useState<Slide[] | null>(null);
  const [toast, setToast] = useState("");
  const toastTimer = useRef(0);

  const notify = useCallback((text: string) => {
    setToast(text);
    clearTimeout(toastTimer.current);
    toastTimer.current = window.setTimeout(() => setToast(""), 4000);
  }, []);

  const refresh = useCallback(
    () => getJson<RecapStatus>(`/api/recap/status${preview()}`).then(setStatus, () => setStatus(null)),
    [],
  );
  useEffect(() => {
    refresh();
  }, [refresh]);

  // The URL says whether the viewer is open, so Back closes it.
  useEffect(() => {
    if (!wanted) return setSlides(null);
    let stale = false;
    getJson<{ slides?: Slide[] }>(`/api/recap${preview()}`).then(
      (data) => {
        if (stale) return;
        if (data.slides?.length) setSlides(data.slides);
        else navigate({ recap: false }, { replace: true });
      },
      () => {
        if (stale) return;
        notify("Your Recap is not ready yet.");
        navigate({ recap: false }, { replace: true });
      },
    );
    return () => {
      stale = true;
    };
  }, [wanted, navigate, notify]);

  const open = () => navigate({ recap: true }, { state: { lanternRecap: 1 } });

  const close = useCallback(() => {
    if (history.state?.lanternRecap) history.back();
    else navigate({ recap: false }, { replace: true });
  }, [navigate]);

  const dismiss = async () => {
    setStatus((s) => s && { ...s, show: false });
    // A failure just means the pill returns on the next refresh.
    await getJson("/api/recap/dismiss", { method: "POST" }).catch(() => {});
    notify("Recap hidden. You can bring it back from the account menu.");
    refresh();
  };

  const restore = async () => {
    await getJson("/api/recap/restore", { method: "POST" }).catch(() => {});
    await refresh();
    open();
  };

  const toggleEnabled = async () => {
    const recapEnabled = !(status ? status.enabled : true);
    await getJson("/api/me/prefs", jsonBody("PUT", { recapEnabled })).catch(() => notify("Could not change the Recap setting."));
    refresh();
  };

  return { status, slides, toast, refresh, open, close, dismiss, restore, toggleEnabled };
}

export type Recap = ReturnType<typeof useRecap>;
