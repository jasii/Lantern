import { useEffect, useState } from "react";
import { getJson, sendJson } from "../lib/api";
import { isSharedWith, shareBody, shareSummary, type HouseholdShares, type ShareTarget } from "../lib/sharing";

/**
 * The server admin's "Share with" control for one card or one collection: a checkbox per household.
 * A household also sees a card through any collection that is shared with it.
 */
export function ShareWith({ target, onError }: { target: ShareTarget; onError?: (message: string) => void }) {
  const [households, setHouseholds] = useState<HouseholdShares[] | null>(null);
  const [error, setError] = useState("");
  const fail = (message: string) => (onError ? onError(message) : setError(message));

  useEffect(() => {
    let stale = false;
    getJson<{ households: HouseholdShares[] }>("/api/admin/sharing").then(
      (data) => !stale && setHouseholds(data.households),
      (err: Error) => !stale && fail(err.message),
    );
    return () => {
      stale = true;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [target.kind, target.id]);

  if (!households) return error ? <p className="form-error" role="alert">{error}</p> : null;

  const change = async (household: HouseholdShares, on: boolean) => {
    setError("");
    try {
      const out = await sendJson<{ households: HouseholdShares[] }>(
        `/api/admin/sharing/${on ? "share" : "unshare"}`,
        "POST",
        shareBody([household.id], target),
      );
      setHouseholds((all) => all?.map((h) => out.households.find((u) => u.id === h.id) ?? h) ?? all);
    } catch (err) {
      fail((err as Error).message);
    }
  };

  return (
    <fieldset className="adm-share">
      <legend className="adm-title">Share with</legend>
      {households.map((h) => (
        <label key={h.id} className="adm-check">
          <input type="checkbox" checked={isSharedWith(h, target)} onChange={(e) => void change(h, e.target.checked)} />
          <span>{h.name}</span>
        </label>
      ))}
      <p className="adm-sub">{shareSummary(households, target)}</p>
      {error && <p className="form-error" role="alert">{error}</p>}
    </fieldset>
  );
}
