import { useEffect, useState, type FormEvent } from "react";
import { getImageModels, getImageSettings, saveImageSettings, testImageSettings, type ImageSettings as Saved } from "../../lib/artApi";
import { useAiReload } from "../../components/Ai";
import { pictureModelNote, savedText } from "../../lib/ai";
import { useAdmin } from "../context";
import { ModelPicker, useModelList } from "./ModelPicker";
import { SettingGroup } from "./Setting";

const PROVIDERS: [string, string][] = [
  ["", "Off"],
  ["openai", "OpenAI"],
  ["gemini", "Google Gemini"],
];

/** Words under the key box: what is saved, or whether the text key is shared. */
export function keyHint(saved: Saved | undefined, provider: string): string {
  if (saved?.has_key && saved.provider === provider) return `Saved, ends in ${saved.key_last4}`;
  if (saved?.uses_text_key && saved.provider === provider) return "Using the same key as the AI assistant";
  return "Paste API key";
}

export function ImageSettings({ asked = false }: { asked?: boolean }) {
  const { onError } = useAdmin();
  const reloadStatus = useAiReload();
  const [saved, setSaved] = useState<Saved>();
  const [provider, setProvider] = useState("");
  const [model, setModel] = useState("");
  const [style, setStyle] = useState("");
  const [key, setKey] = useState("");
  const [clearKey, setClearKey] = useState(false);
  const [status, setStatus] = useState("");
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState(false);
  // Only the saved provider can be asked, with the saved key.
  const models = useModelList(getImageModels, provider, open && !key && !!saved?.has_key && saved.provider === provider);

  const load = (s: Saved) => {
    setSaved(s);
    setProvider(s.provider);
    setModel(s.model);
    setStyle(s.style);
  };

  useEffect(() => {
    getImageSettings().then(load, (err: Error) => onError(err.message));
  }, [onError]);

  const save = async () => {
    const out = await saveImageSettings({ provider, model, style, api_key: key || null, clear_key: clearKey });
    if (key || clearKey || provider !== saved?.provider || models.error) models.reload();
    load(out);
    reloadStatus();
    setKey("");
    setClearKey(false);
    return out.provider && !out.ready && !out.problem ? "Saved. Add a key to make pictures." : savedText(out);
  };

  const run = async (work: () => Promise<string>, doing = "Working…") => {
    setStatus(doing);
    setBusy(true);
    try {
      setStatus(await work());
    } catch (err) {
      setStatus((err as Error).message);
    }
    setBusy(false);
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    void run(save);
  };
  const test = () =>
    run(async () => {
      await save();
      const { ok, message } = await testImageSettings();
      if (ok) {
        // A picture clears a problem the look-up had found.
        setSaved((s) => ({ ...s!, problem: "", ready: true }));
        reloadStatus();
      }
      return message;
    }, "Making a test picture. This can take a minute…");

  const chosen = model.trim() || saved?.defaultModels?.[provider] || "";
  const savedModel = saved && (saved.model.trim() || saved.defaultModels?.[saved.provider]);
  const modelNote = pictureModelNote(models.details?.find((m) => m.id === chosen) ?? (saved?.provider === provider && savedModel === chosen ? saved.abilities : undefined));

  const on = provider !== "";
  const providerName = PROVIDERS.find(([value]) => value === saved?.provider)?.[1];
  const state = saved && (saved.provider && !saved.ready ? `${providerName} · ${saved.problem ? "Needs attention" : "Needs a key"}` : providerName);

  return (
    <SettingGroup title="Pictures" state={state} asked={asked} onOpen={() => setOpen(true)}>
      <p className="summary-hint">Lets you make card and collection pictures with AI. Sends the title, author and description of a card to the provider. Never usernames.</p>
      {saved?.problem && <p className="form-error" role="alert">{saved.problem}</p>}
      <form className="stack-form adm-ai-form" onSubmit={submit}>
        <div className="set-fields">
          <label>Provider
            <select className="select-input" value={provider} onChange={(e) => { setProvider(e.target.value); setModel(e.target.value === saved?.provider ? saved.model : ""); }}>
              {PROVIDERS.map(([value, label]) => (
                <option key={value} value={value}>{label}</option>
              ))}
            </select>
          </label>
          {on && (
            <>
              <label>API key
                <input type="password" className="adm-input" autoComplete="off" placeholder={keyHint(saved, provider)} value={key} onChange={(e) => setKey(e.target.value)} />
              </label>
              <ModelPicker key={provider} value={model} onChange={setModel} list={models} defaultModel={saved?.defaultModels?.[provider] || saved?.defaultModel} note={modelNote} />
              <label className="set-wide">Style (empty uses the default)
                <textarea className="adm-input" rows={3} placeholder={saved?.defaultStyle} value={style} onChange={(e) => setStyle(e.target.value)} />
              </label>
            </>
          )}
        </div>
        {on && saved?.has_key && <label className="adm-check"><input type="checkbox" checked={clearKey} onChange={(e) => setClearKey(e.target.checked)} /> Remove saved key</label>}
        <div className="set-actions">
          <button type="submit" className="primary-btn" disabled={busy}>Save</button>
          {on && <button type="button" className="back-btn" disabled={busy} onClick={() => void test()}>Test</button>}
          <span className="summary-hint" role="status">{status}{saved && on && !saved.ready && !saved.problem && !status ? "Not ready yet: add a key." : ""}</span>
        </div>
        {on && <p className="summary-hint">Test saves your changes, then makes one picture. Your provider may charge for it.</p>}
      </form>
    </SettingGroup>
  );
}
