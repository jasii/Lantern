import { useState } from "react";
import { AiButton } from "../components/Ai";
import { sendJson } from "../lib/api";
import { CardLink } from "./bits";
import { capital, count } from "./format";
import { langName, languageChoices } from "./languages";
import { categoryChoices, mergeSuggestions, pickBody, suggestStatus, type Pick, type Picks, type SuggestReply } from "./detailPicks";
import type { MissingDetails } from "./types";

interface Props {
  cards: MissingDetails[];
  categories: string[];
  languages: string[];
  onSaved: () => void;
}

/** The cards with no category or language, each with a picker for what is missing. The AI only fills in the pickers. */
export function MissingDetailsPanel({ cards, categories, languages, onSaved }: Props) {
  const [picks, setPicks] = useState<Picks>({});
  const [busy, setBusy] = useState<"" | "asking" | "saving">("");
  const [status, setStatus] = useState("");
  const ready = cards.filter((c) => pickBody(c, picks[c.slug]));
  const noCategory = cards.filter((c) => !c.category).length;
  const noLanguage = cards.filter((c) => !c.language).length;

  const pick = (slug: string, change: Pick) => setPicks((all) => ({ ...all, [slug]: { ...all[slug], ...change } }));

  const ask = async () => {
    setBusy("asking");
    setStatus("Asking the AI. This can take a minute.");
    try {
      const reply = await sendJson<SuggestReply>("/api/admin/ai/suggest-details", "POST", {});
      setPicks((all) => mergeSuggestions(all, reply.suggestions));
      setStatus(suggestStatus(reply));
    } catch (err) {
      setStatus((err as Error).message);
    } finally {
      setBusy("");
    }
  };

  const save = async (list: MissingDetails[]) => {
    setBusy("saving");
    setStatus("");
    let saved = 0;
    try {
      for (const card of list) {
        await sendJson(`/api/admin/cards/${encodeURIComponent(card.slug)}`, "PATCH", pickBody(card, picks[card.slug]) ?? {});
        saved++;
      }
      setStatus(`Saved ${count(saved, "card")}.`);
    } catch (err) {
      setStatus(`${saved ? `Saved ${count(saved, "card")}, then stopped: ` : ""}${(err as Error).message}`);
    } finally {
      setBusy("");
      if (saved) onSaved();
    }
  };

  const select = (card: MissingDetails, key: "category" | "language", label: string, options: string[], name: (value: string) => string) => {
    const value = picks[card.slug]?.[key] ?? "";
    const all = value && !options.includes(value) ? [...options, value] : options;
    return (
      <label className="miss-field">
        <span>{label}</span>
        <select className="select-input" value={value} disabled={!!busy} aria-label={`${label} for ${card.title}`} onChange={(e) => pick(card.slug, { [key]: e.target.value })}>
          <option value="">Choose</option>
          {all.map((o) => <option key={o} value={o}>{name(o)}</option>)}
        </select>
      </label>
    );
  };

  return (
    <section className="panel adm-wide">
      <div className="panel-header miss-head">
        <h2>Needs a category or language</h2>
        <div className="miss-actions">
          <AiButton feature="text" disabled={!!busy} onClick={ask}>Suggest with AI</AiButton>
          <button type="button" className="primary-btn" disabled={!!busy || !ready.length} onClick={() => save(ready)}>
            {ready.length ? `Save ${count(ready.length, "card")}` : "Save"}
          </button>
        </div>
      </div>
      <p className="summary-hint" role="status">{status || `${noCategory} uncategorized, ${noLanguage} with an unknown language.`}</p>
      <ul className="miss-list">
        {cards.map((card) => (
          <li key={card.slug}>
            <div className="miss-card">
              <strong><CardLink slug={card.slug} title={card.title} /></strong>
              {card.author && <span className="adm-sub">{card.author}</span>}
              {picks[card.slug]?.reason && <span className="adm-sub">AI: {picks[card.slug].reason}</span>}
            </div>
            {!card.category && select(card, "category", "Category", categoryChoices(categories), capital)}
            {!card.language && select(card, "language", "Language", languageChoices(languages), langName)}
          </li>
        ))}
      </ul>
    </section>
  );
}
