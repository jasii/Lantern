import { useState } from "react";
import type { Route } from "../../app/route";
import type { RefreshSummary } from "../../app/useLibrary";
import { count } from "../format";
import { ActivityLog } from "./ActivityLog";
import { AiSettings } from "./AiSettings";
import { ConnectAi, Devices } from "./Devices";
import { DownloadSettings } from "./DownloadSettings";
import { ImageSettings } from "./ImageSettings";
import { RecapSettings } from "./RecapSettings";
import { SettingRow } from "./Setting";
import { YoutubeSettings } from "./YoutubeSettings";
import { useAdmin } from "../context";
import { useLoad } from "../useLoad";
import type { Token } from "./Devices";

function LibraryRefresh({ refresh }: { refresh: () => Promise<RefreshSummary> }) {
  const [status, setStatus] = useState("Looks for books added to or removed from the server.");
  const [busy, setBusy] = useState(false);

  const run = async () => {
    setBusy(true);
    setStatus("Refreshing...");
    try {
      const { total, added, removed } = await refresh();
      const changes = [added && `${count(added, "book")} added`, removed && `${count(removed, "book")} removed`].filter(Boolean);
      setStatus(`${changes.join(", ") || "No new books"}. ${count(total, "book")} in the library.`);
    } catch {
      setStatus("Could not refresh the library. Try again.");
    }
    setBusy(false);
  };

  return (
    <SettingRow title="Refresh library" note={<span role="status">{status}</span>}>
      <button type="button" className="back-btn" disabled={busy} onClick={run}>Refresh</button>
    </SettingRow>
  );
}

interface Props {
  section: Route["section"];
  refreshLibrary: () => Promise<RefreshSummary>;
  refreshRecap: () => void;
}

export function SystemTab({ section, refreshLibrary, refreshRecap }: Props) {
  const { onError } = useAdmin();
  // Shared: a token made under "Connect an AI assistant" also shows under "Device tokens".
  const { data, reload } = useLoad<{ tokens?: Token[] }>("/api/auth/tokens", onError);

  return (
    <div className="set-layout">
      <div className="adm-stack">
        <section className="panel set-panel">
          <h2>Library</h2>
          <LibraryRefresh refresh={refreshLibrary} />
          <DownloadSettings refreshLibrary={refreshLibrary} />
          <YoutubeSettings />
        </section>
        <section className="panel set-panel">
          <h2>AI</h2>
          <AiSettings asked={section === "ai"} />
          <ImageSettings asked={section === "pictures"} />
          <RecapSettings onChanged={refreshRecap} />
          <ConnectAi onCreated={reload} />
        </section>
        <Devices tokens={data?.tokens} reloadTokens={reload} />
      </div>
      <ActivityLog />
    </div>
  );
}
