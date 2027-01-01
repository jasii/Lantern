import { useEffect, useState, type FormEvent } from "react";
import { useAiReload } from "../../components/Ai";
import { savedText, textModelNote, type Abilities, type ModelList } from "../../lib/ai";
import { getJson, sendJson } from "../../lib/api";
import { useAdmin } from "../context";
import { ModelPicker, useModelList } from "./ModelPicker";
import { SettingGroup } from "./Setting";

interface Settings {
  provider: string;
  model: string;
  base_url: string;
  enabled: boolean;
  style_rules: string;
  has_key?: boolean;
  key_last4?: string;
  defaultModels?: Record<string, string>;
  /** What is wrong with the saved settings, or "". */
  problem?: string;
  /** What the saved model can do. */
  abilities?: Abilities;
}

const PROVIDERS: [string, string][] = [
  ["anthropic", "Anthropic (Claude)"],
  ["openai", "OpenAI"],
  ["gemini", "Google Gemini"],
  ["openrouter", "OpenRouter"],
  ["custom", "Custom (OpenAI compatible)"],
];

const getModels = () => getJson<ModelList>("/api/admin/ai/models");

export function AiSettings({ asked = false }: { asked?: boolean }) {
  const { onError } = useAdmin();
  const reloadStatus = useAiReload();
  const [saved, setSaved] = useState<Settings>();
  const [form, setForm] = useState<Settings>({ provider: "anthropic", model: "", base_url: "", enabled: false, style_rules: "" });
  const [key, setKey] = useState("");
  const [clearKey, setClearKey] = useState(false);
  const [status, setStatus] = useState("");
  const [open, setOpen] = useState(false);
  // Only the saved provider can be asked, with the saved key.
  const keySaved = saved?.has_key && saved.provider === form.provider;
  const models = useModelList(getModels, form.provider, open && !key && !!(keySaved || (saved?.provider === "custom" && form.provider === "custom" && saved.base_url)));

  useEffect(() => {
    getJson<Settings>("/api/admin/ai/settings").then(
      (s) => {
        setSaved(s);
        setForm(s);
      },
      (err: Error) => onError(err.message),
    );
  }, [onError]);

  const set = (change: Partial<Settings>) => setForm((f) => ({ ...f, ...change }));

  const save = async () => {
    const { provider, model, base_url, enabled, style_rules } = form;
    const out = await sendJson<Partial<Settings> & { note?: string }>("/api/admin/ai/settings", "PUT", {
      provider,
      model,
      base_url,
      enabled,
      style_rules,
      api_key: key || null,
      clear_key: clearKey,
    });
    setSaved((s) => ({ ...s!, ...out }));
    if (key || clearKey || provider !== saved?.provider || base_url !== saved?.base_url || models.error) models.reload();
    setKey("");
    setClearKey(false);
    reloadStatus();
    return savedText(out);
  };

  const run = async (work: () => Promise<string>) => {
    setStatus("Working…");
    try {
      setStatus(await work());
    } catch (err) {
      setStatus((err as Error).message);
    }
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    run(save);
  };
  const test = () =>
    run(async () => {
      await save();
      const { ok, message } = await sendJson<{ ok: boolean; message: string }>("/api/admin/ai/test", "POST", {});
      if (ok) {
        // An answer clears a problem the look-up had found.
        setSaved((s) => ({ ...s!, problem: "" }));
        reloadStatus();
      }
      return message;
    });

  const keyHint = keySaved ? `Saved, ends in ${saved.key_last4}` : form.provider === "custom" ? "Optional" : "Paste API key";

  const chosen = form.model.trim() || saved?.defaultModels?.[form.provider] || "";
  const savedModel = saved && (saved.model.trim() || saved.defaultModels?.[saved.provider]);
  const can = models.details?.find((m) => m.id === chosen) ?? (saved?.provider === form.provider && savedModel === chosen ? saved.abilities : undefined);
  const modelNote = textModelNote(form.provider, can);

  const providerName = PROVIDERS.find(([value]) => value === saved?.provider)?.[1];
  const state = saved && (saved.has_key || saved.provider === "custom"
    ? `${providerName} · ${saved.problem ? "Needs attention" : saved.enabled ? "Suggests automatically" : "Suggests when asked"}`
    : "Not set up");

  return (
    <SettingGroup title="Suggestions and track names" state={state} asked={asked} onOpen={() => setOpen(true)}>
      <p className="summary-hint">Suggests collections and card details, and names tracks from the audio (OpenAI and Google Gemini only). Nothing changes until you accept. Sends book titles, authors and descriptions to the provider, and the start of each track you ask it to name. Never usernames.</p>
      {saved?.problem && <p className="form-error" role="alert">{saved.problem}</p>}
      <form className="stack-form adm-ai-form" onSubmit={submit}>
        <div className="set-fields">
          <label>Provider
            <select className="select-input" value={form.provider} onChange={(e) => set({ provider: e.target.value, model: e.target.value === saved?.provider ? saved.model : "" })}>
              {PROVIDERS.map(([value, label]) => (
                <option key={value} value={value}>{label}</option>
              ))}
            </select>
          </label>
          <label>API key
            <input type="password" className="adm-input" autoComplete="off" placeholder={keyHint} value={key} onChange={(e) => setKey(e.target.value)} />
          </label>
          {form.provider === "custom" && (
            <label className="set-wide">Base URL
              <input type="url" className="adm-input" placeholder="http://localhost:1234/v1" value={form.base_url} onChange={(e) => set({ base_url: e.target.value })} />
            </label>
          )}
          <ModelPicker key={form.provider} value={form.model} onChange={(model) => set({ model })} list={models} defaultModel={saved?.defaultModels?.[form.provider]} mustType={form.provider === "custom"} note={modelNote} />
          <label className="set-wide">Preferences
            <textarea className="adm-input" rows={3} value={form.style_rules} onChange={(e) => set({ style_rules: e.target.value })} />
          </label>
        </div>
        <div>
          <label className="adm-check"><input type="checkbox" checked={form.enabled} onChange={(e) => set({ enabled: e.target.checked })} /> Suggest automatically after uploads and new collections</label>
          {saved?.has_key && <label className="adm-check"><input type="checkbox" checked={clearKey} onChange={(e) => setClearKey(e.target.checked)} /> Remove saved key</label>}
        </div>
        <div className="set-actions">
          <button type="submit" className="primary-btn">Save</button>
          <button type="button" className="back-btn" onClick={test}>Test</button>
          <span className="summary-hint" role="status">{status}</span>
        </div>
      </form>
    </SettingGroup>
  );
}
