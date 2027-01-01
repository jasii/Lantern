import { useCallback, useEffect, useState } from "react";
import type { ModelList } from "../../lib/ai";

export interface LoadedModels extends ModelList {
  loading: boolean;
  /** The list was asked for (a key is saved for this provider). */
  asked: boolean;
}

const NONE: ModelList = { models: [] };

/** The provider's models, asked for once `wanted`, and again after `reload`. */
export function useModelList(load: () => Promise<ModelList>, provider: string, wanted: boolean): LoadedModels & { reload: () => void } {
  const [round, setRound] = useState(0);
  const [got, setGot] = useState<{ id: string; list: ModelList }>();
  const id = `${provider} ${round}`;
  useEffect(() => {
    if (!wanted) return;
    let current = true;
    const keep = (list: ModelList) => current && setGot({ id, list });
    load().then(keep, (err: Error) => keep({ models: [], error: err.message }));
    return () => {
      current = false;
    };
  }, [load, id, wanted]);
  const reload = useCallback(() => setRound((n) => n + 1), []);
  const here = got?.id === id;
  return { ...(here ? got.list : NONE), loading: wanted && !here, asked: wanted || here, reload };
}

const TYPE = "\0type";

interface Props {
  value: string;
  onChange: (model: string) => void;
  list: LoadedModels;
  /** Used when nothing is chosen. */
  defaultModel?: string;
  /** A server of one's own may have no list, so the name is typed when there is nothing to choose from. */
  mustType?: boolean;
  /** What the chosen model can do. */
  note?: string;
}

/** The model as a menu of what the key can use. A name that isn't listed can still be typed. */
export function ModelPicker({ value, onChange, list, defaultModel, mustType = false, note }: Props) {
  const [typing, setTyping] = useState(false);
  const { models, loading, error, asked } = list;
  const typed = typing || (mustType && !models.length && !loading);
  const hint = loading
    ? "Loading the models…"
    : error
      ? `Could not list the models. ${error}`
      : !asked && !mustType
        ? "Add your key and save to see every model."
        : note;

  return (
    <div className="set-model set-wide">
      <label>Model
        {typed ? (
          <input type="text" className="adm-input" autoComplete="off" autoFocus={typing} placeholder={defaultModel || "Model name"} value={value} onChange={(e) => onChange(e.target.value)} />
        ) : (
          <select className="select-input" value={value} onChange={(e) => (e.target.value === TYPE ? setTyping(true) : onChange(e.target.value))}>
            <option value="">{defaultModel ? `Default (${defaultModel})` : "Choose a model"}</option>
            {value && !models.includes(value) && <option value={value}>{value}</option>}
            {models.map((m) => <option key={m} value={m}>{m}</option>)}
            <option value={TYPE}>Type a name…</option>
          </select>
        )}
      </label>
      {typing && <button type="button" className="back-btn" onClick={() => setTyping(false)}>Choose from the list</button>}
      {hint && <p className="summary-hint set-model-note" role={error ? "alert" : undefined}>{hint}</p>}
    </div>
  );
}
