import { useEffect, useMemo, useState } from "react";
import { api, jsonBody } from "../lib/api";
import { categoryOf, filterCards, languageLabel, normalizeLanguages, titleOf, type Filters } from "../lib/cards";
import {
  addSlug,
  dropMissing,
  MAX_SHEET_CARDS,
  pageCountHeader,
  PAPERS,
  removeSlug,
  SHEET_FILE,
  SHEET_URL,
  sheetBlocker,
  sheetBody,
  sheetFull,
  sheetProblem,
  sheetSummary,
  type Paper,
} from "../lib/printSheet";
import type { Card } from "../lib/types";
import { Pager } from "../library/Pager";
import { PageHead } from "./bits";

const PAGE_SIZE = 24;
const BASE_FILTERS: Filters = { category: "all", collection: "", language: "all", age: "all", sort: "title", query: "", page: 1 };

const errorDetail = async (res: Response) => {
  const data = await res.json().catch(() => ({}));
  return typeof data?.detail === "string" ? data.detail : "";
};

/** Print sheet: pick library cards, choose the paper, download a PDF of their covers at card size. */
export function PrintView({ cards }: { cards: Card[] }) {
  const [query, setQuery] = useState("");
  const [search, setSearch] = useState("");
  const [category, setCategory] = useState("all");
  const [language, setLanguage] = useState("all");
  const [page, setPage] = useState(1);
  const [picked, setPicked] = useState<string[]>([]);
  const [paper, setPaper] = useState<Paper>("letter");
  const [cropMarks, setCropMarks] = useState(true);
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState("");
  const [done, setDone] = useState<{ pages: number | null; cards: number } | null>(null);

  useEffect(() => {
    const t = setTimeout(() => {
      setSearch(query.trim());
      setPage(1);
    }, 250);
    return () => clearTimeout(t);
  }, [query]);

  // A card deleted since it was ticked is quietly let go.
  const known = useMemo(() => new Set(cards.map((c) => c.slug)), [cards]);
  useEffect(() => {
    setPicked((now) => (now.every((s) => known.has(s)) ? now : dropMissing(now, known)));
  }, [known]);

  const byslug = useMemo(() => new Map(cards.map((c) => [c.slug, c])), [cards]);
  const categories = useMemo(() => [...new Set(cards.map(categoryOf).filter(Boolean))].sort(), [cards]);
  const languages = useMemo(() => [...new Set(cards.flatMap((c) => normalizeLanguages(c.card?.Languages)))].sort(), [cards]);

  const filtered = useMemo(() => filterCards(cards, { ...BASE_FILTERS, category, language, query: search }), [cards, category, language, search]);
  const pages = Math.max(1, Math.ceil(filtered.length / PAGE_SIZE));
  const here = Math.min(page, pages);
  const shown = filtered.slice((here - 1) * PAGE_SIZE, here * PAGE_SIZE);
  const full = sheetFull(picked);
  const blocker = sheetBlocker(picked.length);

  const toggle = (slug: string) => {
    setDone(null);
    setPicked((now) => (now.includes(slug) ? removeSlug(now, slug) : addSlug(now, slug)));
  };

  const download = async () => {
    if (blocker || busy) return;
    setBusy(true);
    setProblem("");
    setDone(null);
    try {
      const res = await api(SHEET_URL, jsonBody("POST", sheetBody(picked, paper, cropMarks)));
      if (!res.ok) {
        const detail = await errorDetail(res);
        if (res.status === 404) {
          // Let go of the cards the server could not find, so the next try can work.
          const gone = new Set(detail.replace(/^Card not found:\s*/, "").split(",").map((s: string) => s.trim()));
          setPicked((now) => now.filter((s) => !gone.has(s)));
        }
        setProblem(sheetProblem(res.status, detail));
      } else {
        const blob = await res.blob();
        const url = URL.createObjectURL(blob);
        const link = document.createElement("a");
        link.href = url;
        link.download = SHEET_FILE;
        document.body.append(link);
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(url), 10_000);
        setDone({ pages: pageCountHeader(res.headers.get("X-Page-Count")), cards: picked.length });
      }
    } catch {
      setProblem("The sheet could not be made. Check the connection and try again.");
    }
    setBusy(false);
  };

  return (
    <div className="cc-print">
      <PageHead title="Print card covers">
        Pick cards, then download a sheet of their covers to cut out.
      </PageHead>
      <p className="cc-hint cc-quiet">Cards print at 54 x 85.6 mm, nine per page. Print at 100%, not "fit to page".</p>

      <div className="cc-print-grid">
        <section className="cc-print-pick panel cc-work-panel" aria-labelledby="cc-pick-title">
          <h3 id="cc-pick-title" className="cc-col-title">Cards in your library</h3>
          <div className="cc-toolbar" role="search">
            <label className="cc-field cc-search">
              <span className="cc-label">Search</span>
              <input type="search" className="adm-input" placeholder="Title, author or track" value={query} onChange={(e) => setQuery(e.target.value)} />
            </label>
            <label className="cc-field">
              <span className="cc-label">Category</span>
              <select className="select-input" value={category} onChange={(e) => (setCategory(e.target.value), setPage(1))}>
                <option value="all">All categories</option>
                {categories.map((c) => <option key={c} value={c}>{c}</option>)}
              </select>
            </label>
            <label className="cc-field">
              <span className="cc-label">Language</span>
              <select className="select-input" value={language} onChange={(e) => (setLanguage(e.target.value), setPage(1))}>
                <option value="all">All languages</option>
                {languages.map((l) => <option key={l} value={l}>{languageLabel(l)}</option>)}
              </select>
            </label>
          </div>

          {cards.length === 0 && <p className="cc-empty" role="status">The library has no cards yet.</p>}
          {cards.length > 0 && filtered.length === 0 && <p className="cc-empty" role="status">No cards match. Try other words or filters.</p>}
          {full && <p className="cc-hint" role="status">The sheet is full ({MAX_SHEET_CARDS} cards). Remove one to add another.</p>}

          <ul className="cc-books cc-print-books" aria-label="Cards">
            {shown.map((c) => {
              const on = picked.includes(c.slug);
              const blocked = !on && full;
              return (
                <li key={c.slug} className={`cc-book${on ? " is-picked" : ""}`}>
                  <label className={`cc-print-card${blocked ? " is-blocked" : ""}`}>
                    <span className="cc-print-art">
                      {c.coverUrl ? <img src={c.coverUrl} alt="" loading="lazy" /> : <span className="cc-print-noart" aria-hidden="true" />}
                      <input type="checkbox" className="cc-print-check" checked={on} disabled={blocked} aria-label={`Add ${titleOf(c)} to the sheet`} onChange={() => toggle(c.slug)} />
                    </span>
                    <span className="cc-book-body">
                      <strong className="cc-book-title">{titleOf(c)}</strong>
                      <span className="cc-book-author">{c.card?.Author || " "}</span>
                    </span>
                  </label>
                </li>
              );
            })}
          </ul>
          <Pager page={here} pages={pages} total={filtered.length} onChange={(p) => (setPage(p), window.scrollTo({ top: 0 }))} />
        </section>

        <aside className="cc-print-side panel" aria-labelledby="cc-sheet-title">
          <h3 id="cc-sheet-title" className="cc-col-title">Your sheet</h3>
          <p className="cc-print-count" role="status">
            <strong>{picked.length}</strong> of {MAX_SHEET_CARDS} cards picked
          </p>
          {picked.length === 0 ? (
            <p className="cc-hint">Tick cards on the left. They print in the order you pick them.</p>
          ) : (
            <>
              <ol className="cc-tray" aria-label="Picked cards">
                {picked.map((slug, i) => {
                  const c = byslug.get(slug);
                  const name = c ? titleOf(c) : slug;
                  return (
                    <li key={slug}>
                      <span className="cc-tray-n" aria-hidden="true">{i + 1}</span>
                      <span className="cc-tray-name">{name}</span>
                      <button type="button" className="cc-mini-btn" aria-label={`Remove ${name} from the sheet`} onClick={() => toggle(slug)}>✕</button>
                    </li>
                  );
                })}
              </ol>
              <button type="button" className="adm-link cc-link" onClick={() => (setPicked([]), setDone(null))}>Clear all</button>
            </>
          )}

          <div className="cc-print-opts">
            <label className="cc-field">
              <span className="cc-label">Paper</span>
              <select className="select-input" value={paper} onChange={(e) => setPaper(e.target.value as Paper)}>
                {PAPERS.map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
              </select>
            </label>
            <label className="adm-check">
              <input type="checkbox" checked={cropMarks} onChange={(e) => setCropMarks(e.target.checked)} />
              <span>Crop marks</span>
            </label>
          </div>
        </aside>
      </div>

      <div className="cc-bar" role="region" aria-label="Download the sheet">
        <p className="cc-bar-info" role="status">
          <strong>{sheetSummary(picked.length)}</strong>
          {done && <span>Downloaded {SHEET_FILE}{done.pages ? `, ${done.pages} ${done.pages === 1 ? "page" : "pages"}` : ""}</span>}
        </p>
        <div className="cc-bar-act">
          {(problem || blocker) && <p id="cc-print-why" className={problem ? "form-error" : "cc-hint"} role={problem ? "alert" : undefined}>{problem || blocker}</p>}
          <button type="button" className="primary-btn" disabled={!!blocker || busy} aria-describedby={blocker ? "cc-print-why" : undefined} onClick={() => void download()}>
            {busy ? "Making the PDF…" : "Download PDF"}
          </button>
        </div>
      </div>
    </div>
  );
}
