import { useEffect, useState } from "react";
import { getJson, sendJson } from "../../lib/api";
import { useAdmin } from "../context";
import { SettingRow } from "./Setting";

export function DownloadSettings({ refreshLibrary }: { refreshLibrary: () => Promise<unknown> }) {
  const { onError } = useAdmin();
  const [allow, setAllow] = useState<boolean>();

  useEffect(() => {
    getJson<{ allowDownloads: boolean }>("/api/admin/settings").then(
      (s) => setAllow(s.allowDownloads),
      (err: Error) => onError(err.message),
    );
  }, [onError]);

  const change = async (next: boolean) => {
    setAllow(next);
    try {
      await sendJson("/api/admin/settings", "PUT", { allowDownloads: next });
      // The cards carry the download links, so reload them to show or hide the buttons.
      await refreshLibrary();
    } catch (err) {
      setAllow(!next);
      onError((err as Error).message);
    }
  };

  return (
    <SettingRow title="Card downloads" note="When off, the download buttons are hidden and the files cannot be fetched.">
      <label className="adm-check">
        <input type="checkbox" checked={!!allow} disabled={allow === undefined} onChange={(e) => change(e.target.checked)} /> Allow
      </label>
    </SettingRow>
  );
}
