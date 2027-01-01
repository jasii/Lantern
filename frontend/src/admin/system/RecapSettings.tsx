import { useEffect, useState } from "react";
import { AiSetupLink, useAi } from "../../components/Ai";
import { getJson, sendJson } from "../../lib/api";
import { useAdmin } from "../context";
import { SettingRow } from "./Setting";

interface Saved {
  recapEnabled: boolean;
  recapEveryone: boolean;
}

/** Turns the Lantern Recap on or off for the server, and says which families get it. It needs the AI. */
export function RecapSettings({ onChanged }: { onChanged: () => void }) {
  const { onError } = useAdmin();
  const ai = useAi("text");
  const [saved, setSaved] = useState<Saved>();

  useEffect(() => {
    getJson<Saved>("/api/admin/settings").then(setSaved, (err: Error) => onError(err.message));
  }, [onError]);

  const change = async (next: Partial<Saved>) => {
    const before = saved!;
    setSaved({ ...before, ...next });
    try {
      setSaved(await sendJson<Saved>("/api/admin/settings", "PUT", next));
      onChanged();
    } catch (err) {
      setSaved(before);
      onError((err as Error).message);
    }
  };

  const ready = ai.state === "ready";
  const on = ready && !!saved?.recapEnabled;
  return (
    <>
      <SettingRow title="Lantern Recap" note={ai.state === "off" ? "A look back at the year's listening, every December. Off until the AI is set up." : "A look back at the year's listening, every December."}>
        {ai.state === "off" && <AiSetupLink ai={ai} />}
        <label className="adm-check">
          <input type="checkbox" checked={on} disabled={!ready || !saved} onChange={(e) => void change({ recapEnabled: e.target.checked })} /> On
        </label>
      </SettingRow>
      {on && (
        <SettingRow title="Recap for all families" note="When off, only your own family gets it. The AI writes lines for your family only; other families get built-in ones. Parents can turn it off for themselves and for each child.">
          <label className="adm-check">
            <input type="checkbox" checked={saved.recapEveryone} onChange={(e) => void change({ recapEveryone: e.target.checked })} /> Everyone
          </label>
        </SettingRow>
      )}
    </>
  );
}
