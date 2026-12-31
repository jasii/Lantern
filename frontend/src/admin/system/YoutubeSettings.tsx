import { useState } from "react";
import { ConfirmDialog, Switch } from "../../cards/bits";
import { useYoutube } from "../../cards/useYoutube";
import { sendJson } from "../../lib/api";
import { YOUTUBE_AUTO_UPDATE_URL, YOUTUBE_ROLLBACK_URL, YOUTUBE_UPDATE_URL, type YoutubeStatus } from "../../lib/youtube";
import { ago } from "../format";
import { SettingGroup } from "./Setting";

/** yt-dlp's version and updates; nothing at all where the server has none. */
export function YoutubeSettings() {
  const { status, set } = useYoutube(true);
  const [problem, setProblem] = useState("");
  const [asking, setAsking] = useState(false);
  const [sending, setSending] = useState(false);
  if (!status?.configured) return null;

  const send = async (url: string, method: "POST" | "PUT", body: object) => {
    setSending(true);
    setProblem("");
    try {
      set(await sendJson<YoutubeStatus>(url, method, body));
    } catch (err) {
      setProblem((err as Error).message);
    }
    setSending(false);
    setAsking(false);
  };

  return (
    <>
      <YoutubeDetails
        status={status}
        problem={problem}
        sending={sending}
        onUpdate={() => void send(YOUTUBE_UPDATE_URL, "POST", {})}
        onRollback={() => setAsking(true)}
        onAuto={(enabled) => void send(YOUTUBE_AUTO_UPDATE_URL, "PUT", { enabled })}
      />
      {asking && (
        <ConfirmDialog title={`Go back to ${status.previous}?`} confirm="Go back" cancel="Cancel" busy={sending} onConfirm={() => void send(YOUTUBE_ROLLBACK_URL, "POST", {})} onCancel={() => setAsking(false)}>
          The newer version is not installed again by itself.
        </ConfirmDialog>
      )}
    </>
  );
}

interface DetailsProps {
  status: YoutubeStatus;
  /** Why the last button did not work, or "". */
  problem: string;
  sending: boolean;
  onUpdate: () => void;
  onRollback: () => void;
  onAuto: (enabled: boolean) => void;
}

export function YoutubeDetails({ status, problem, sending, onUpdate, onRollback, onAuto }: DetailsProps) {
  const off = sending || !!status.busy || !status.available;
  return (
    <SettingGroup title="yt-dlp" state={status.available ? (status.version ? `YouTube audio, version ${status.version}` : "YouTube audio") : "Not running"}>
      <p className="summary-hint">The open source program that gets the audio for cards made from a YouTube link.</p>
      <p className="summary-hint">Last checked: {ago(status.checkedAt ?? undefined)}</p>
      {status.problem && <p className="summary-hint">Last problem: {status.problem}</p>}
      <Switch checked={!!status.autoUpdate} disabled={off || status.autoUpdate === null} onChange={onAuto} label="Update by itself" hint="Checks once a day" />
      <div className="set-actions">
        <button type="button" className="back-btn" disabled={off} onClick={onUpdate}>Update now</button>
        {status.previous && <button type="button" className="back-btn" disabled={off} onClick={onRollback}>Go back to {status.previous}</button>}
        <a className="set-link" href="https://github.com/yt-dlp/yt-dlp" target="_blank" rel="noopener noreferrer">
          yt-dlp on GitHub
          <span className="summary-hint">Opens in a new tab</span>
        </a>
        <span className="summary-hint" role="status">{status.busy === "update" ? "Updating…" : status.busy === "rollback" ? "Going back…" : ""}</span>
      </div>
      {problem && <p className="form-error" role="alert">{problem}</p>}
    </SettingGroup>
  );
}
