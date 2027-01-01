import { useEffect, useMemo, useRef, useState } from "react";
import { getJson, sendJson } from "../lib/api";
import type { AbsItem, AbsSource } from "../lib/absSources";
import {
  acceptAll,
  acceptAllTracks,
  acceptTrackTitles,
  applySuggestedTitles,
  pendingTracks,
  hasSuggestion,
  initialTracks,
  artForRows,
  applyTrackEdits,
  artToApply,
  tracksForRows,
  tracksToApply,
  withLoadedTracks,
  type ChosenTracks,
  type PreviewTrack,
  type RowTracks,
  type TrackIconPick,
  type ChosenArt,
  collectionBody,
  everyone,
  householdsBody,
  initialRows,
  jobItems,
  percent,
  readyRows,
  retryBody,
  setCollectionForAll,
  setLanguageForAll,
  summary,
  suggestionCount,
  toggleHousehold,
  type CollectionChoice,
  type HouseholdChoice,
  type ImportJob,
  type ReviewRow,
  type SuggestResponse,
} from "../lib/absImport";
import type { HouseholdShares } from "../lib/sharing";
import { AiSetupLink, useAi } from "../components/Ai";
import { Combobox } from "../components/Combobox";
import { COMMON_LANGUAGES, mergeOptions } from "../lib/combobox";
import type { CardFacets } from "../lib/cardEdit";
import { IconPicker, type IconChoice } from "../components/IconPicker";
import { artProblem, IMAGE_ACCEPT, uploadCardArt } from "../lib/artApi";
import { count } from "../admin/format";
import { useCards } from "./context";
import { ProgressBar } from "./bits";

const BASE = "/api/admin/abs-import";
const NEW = "__new";

export type ImportStart = { kind: "review"; source: AbsSource; items: AbsItem[] } | { kind: "job"; jobId: string };

interface Props {
  start: ImportStart;
  /** Back to the book browser. `changed` is true when cards were made. */
  onClose: (changed: boolean) => void;
}

/** Review the picked books (with the AI's suggestions), then make the cards in the background and watch it. */
export function AbsImport({ start, onClose }: Props) {
  const [jobId, setJobId] = useState(start.kind === "job" ? start.jobId : "");
  const [made, setMade] = useState(false);
  const [art, setArt] = useState<ChosenArt>({});
  const [tracks, setTracks] = useState<ChosenTracks>({});

  if (jobId) return <JobView jobId={jobId} art={art} tracks={tracks} onNew={setJobId} onMade={() => setMade(true)} onClose={() => onClose(made)} />;
  if (start.kind === "review") return <Review source={start.source} picked={start.items} onStarted={(id, chosen, trackChoices) => (setArt(chosen), setTracks(trackChoices), setJobId(id))} onBack={() => onClose(false)} />;
  return null;
}

// --- review ----------------------------------------------------------------------------------

function Review({ source, picked, onStarted, onBack }: { source: AbsSource; picked: AbsItem[]; onStarted: (id: string, art: ChosenArt, tracks: ChosenTracks) => void; onBack: () => void }) {
  const [data, setData] = useState<SuggestResponse | null>(null);
  const [rows, setRows] = useState<ReviewRow[]>([]);
  const [households, setHouseholds] = useState<HouseholdShares[]>([]);
  const [share, setShare] = useState<HouseholdChoice>(everyone);
  const [batch, setBatch] = useState<CollectionChoice>({ kind: "none" });
  const [batchLanguage, setBatchLanguage] = useState("");
  const [facets, setFacets] = useState<CardFacets>({ categories: [], languages: [] });
  const [problem, setProblem] = useState("");
  const [busy, setBusy] = useState(false);
  const [art, setArt] = useState<ChosenArt>({});
  const [tracks, setTracks] = useState<ChosenTracks>({});

  useEffect(() => {
    let stale = false;
    Promise.all([
      sendJson<SuggestResponse>(`${BASE}/suggest`, "POST", { sourceId: source.id, itemIds: picked.map((i) => i.id) }),
      getJson<{ households: HouseholdShares[] }>("/api/admin/sharing"),
      // Only suggestions: the form still works without them.
      getJson<CardFacets>("/api/admin/card-facets").catch(() => ({ categories: [], languages: [] }) as CardFacets),
    ]).then(
      ([suggested, sharing, found]) => {
        if (stale) return;
        setFacets(found);
        setData(suggested);
        setRows(initialRows(picked, suggested));
        setTracks(initialTracks(suggested));
        setHouseholds(sharing.households);
      },
      (err: Error) => !stale && setProblem(err.message),
    );
    return () => {
      stale = true;
    };
  }, [source.id, picked]);

  const ai = useAi("text");
  const edit = (id: string, change: Partial<ReviewRow>) => setRows((all) => all.map((r) => (r.itemId === id ? { ...r, ...change } : r)));
  const ready = readyRows(rows);
  const categories = useMemo(() => mergeOptions(facets.categories, data?.categories), [facets, data]);
  const languages = useMemo(() => mergeOptions(facets.languages, data?.languages ?? COMMON_LANGUAGES), [facets, data]);
  const suggestions = suggestionCount(rows);

  const submit = async () => {
    setBusy(true);
    setProblem("");
    try {
      const job = await sendJson<ImportJob>(`${BASE}/jobs`, "POST", {
        sourceId: source.id,
        items: jobItems(rows),
        batchCollection: collectionBody(batch),
        households: householdsBody(share),
      });
      onStarted(job.id, artForRows(rows, art), tracksForRows(rows, tracks));
    } catch (err) {
      setProblem((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <section className="cc-review" aria-labelledby="cc-review-title">
      <h3 id="cc-review-title" className="cc-col-title">Review the cards from {source.name}</h3>
      <div className="abs-select-row">
        <button type="button" className="back-btn" onClick={onBack}>Back to the books</button>
      </div>
      {problem && <p className="form-error" role="alert">{problem}</p>}
      {!data && !problem && <p className="adm-sub" role="status">Reading {count(picked.length, "book")} and asking for suggestions…</p>}
      {data && (
        <>
          <p className="adm-sub" role="status">
            {data.aiReady
              ? `AI suggestions are on. ${suggestions} of ${count(rows.length, "book")} ${suggestions === 1 ? "has" : "have"} a suggestion. Nothing changes until you accept it.`
              : <>{ai.state === "off" ? "AI isn't ready" : "Automatic AI suggestions are off"}, so details come from Audiobookshelf. You can type your own below. <AiSetupLink ai={ai}>{ai.state === "off" ? undefined : "AI settings"}</AiSetupLink></>}
          </p>
          <div className="abs-batch">
            <button type="button" className="primary-btn" disabled={suggestions === 0} onClick={() => (setRows(acceptAll(rows)), setTracks(acceptAllTracks(rows, tracks)))}>Accept all suggestions</button>
            <CollectionPicker label="One collection for all" choice={batch} collections={data.collections} onChange={setBatch} apply={() => setRows(setCollectionForAll(rows, batch))} />
            <span className="abs-collection">
              <Combobox label="One language for all" value={batchLanguage} onChange={setBatchLanguage} options={languages} maxLength={50} placeholder="English" />
              <button type="button" className="back-btn" disabled={!batchLanguage.trim()} onClick={() => setRows(setLanguageForAll(rows, batchLanguage.trim()))}>Set for all</button>
            </span>
          </div>
          {rows.length === 0 && <p className="cc-empty">No books to review.</p>}
          <ul className="abs-review">
            {rows.map((row) => (
              <ReviewItem key={row.itemId} row={row} sourceId={source.id} tracks={tracks[row.itemId]} onTracks={(next) => setTracks((all) => ({ ...all, [row.itemId]: next }))} art={art[row.itemId]} onArt={(file) => setArt((all) => { const next = { ...all }; if (file) next[row.itemId] = file; else delete next[row.itemId]; return next; })} data={data} categories={categories} languages={languages} onChange={(c) => edit(row.itemId, c)} />
            ))}
          </ul>
          <ShareRow households={households} choice={share} onChange={setShare} />
          <div className="cc-bar" role="region" aria-label="Make the cards">
            <p className="cc-bar-info" role="status">
              <strong>{count(ready.length, "card")}</strong>
              <span>{share.all || share.ids.length ? "to make" : "Not shared with any family yet: the cards stay hidden until you share them."}</span>
            </p>
            <div className="cc-bar-act">
              <button type="button" className="primary-btn" disabled={busy || ready.length === 0} onClick={() => void submit()}>
                {busy ? "Starting…" : `Make ${count(ready.length, "card")}`}
              </button>
            </div>
          </div>
        </>
      )}
    </section>
  );
}

function CollectionPicker({ label, choice, collections, onChange, apply }: { label: string; choice: CollectionChoice; collections: { id: string; name: string }[]; onChange: (c: CollectionChoice) => void; apply?: () => void }) {
  const value = choice.kind === "existing" ? choice.id : choice.kind === "new" ? NEW : "";
  return (
    <span className="abs-collection">
      <label>
        <span>{label}</span>
        <select className="select-input" value={value} onChange={(e) => onChange(e.target.value === NEW ? { kind: "new", name: "" } : e.target.value ? { kind: "existing", id: e.target.value } : { kind: "none" })}>
          <option value="">No collection</option>
          {collections.map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
          <option value={NEW}>New collection…</option>
        </select>
      </label>
      {choice.kind === "new" && (
        <label>
          <span>New collection name</span>
          <input type="text" className="adm-input" maxLength={60} value={choice.name} onChange={(e) => onChange({ kind: "new", name: e.target.value })} />
        </label>
      )}
      {apply && <button type="button" className="back-btn" onClick={apply}>Set for all</button>}
    </span>
  );
}

function ReviewItem({ row, sourceId, tracks, onTracks, art, onArt, data, categories, languages, onChange }: { row: ReviewRow; sourceId: string; tracks?: RowTracks; onTracks: (next: RowTracks) => void; art?: File; onArt: (file: File | null) => void; data: SuggestResponse; categories: string[]; languages: string[]; onChange: (c: Partial<ReviewRow>) => void }) {
  const id = `abs-row-${row.itemId}`;
  const out = row.skipped || !!row.problem;
  return (
    <li className={`abs-review-row${out ? " left-out" : ""}`}>
      <fieldset className="abs-review-fields" disabled={out}>
        <legend className="sr-only">{row.title || "Book"}</legend>
        <PictureChooser coverUrl={row.coverUrl} art={art} onArt={onArt} />
        {row.problem && <p className="form-error abs-review-wide" role="alert">{row.problem} This book will be left out.</p>}
        <div className="abs-review-head">
          <label><span>Title</span><input id={`${id}-title`} type="text" className="adm-input" maxLength={300} value={row.title} onChange={(e) => onChange({ title: e.target.value })} /></label>
          <label><span>Author</span><input type="text" className="adm-input" maxLength={300} value={row.author} onChange={(e) => onChange({ author: e.target.value })} /></label>
        </div>
        <div className="abs-review-body">
          <div className="abs-review-line">
            <Combobox label="Category" value={row.category} onChange={(category) => onChange({ category })} options={categories} maxLength={100} />
            <Combobox label="Age" value={row.age} onChange={(age) => onChange({ age })} options={data.ageRanges} maxLength={50} placeholder="4-7" />
          </div>
          <div className="abs-review-line">
            <Combobox label="Language" value={row.language} onChange={(language) => onChange({ language })} options={languages} maxLength={50} placeholder="English" />
            <CollectionPicker label="Collection" choice={row.collection} collections={data.collections} onChange={(collection) => onChange({ collection })} />
          </div>
          <label><span>Description</span><textarea className="adm-input abs-review-desc" rows={4} maxLength={5000} value={row.description} onChange={(e) => onChange({ description: e.target.value })} /></label>
          {!out && <RowTrackEditor sourceId={sourceId} itemId={row.itemId} title={row.title} edit={tracks} onEdit={onTracks} suggested={row.trackTitles} />}
        </div>
      </fieldset>
      <div className="abs-review-foot">
        {row.suggestion && !out && <span className="adm-badge" title="The AI made a suggestion for this book">AI</span>}
        {hasSuggestion(row) && !out && <button type="button" className="back-btn" onClick={() => (onChange({ ...acceptAll([row])[0] }), tracks && onTracks(acceptTrackTitles(row, tracks) as RowTracks))}>Use suggestion</button>}
        {!row.suggestion && row.aiError && !out && <span className="adm-sub">No AI suggestion: {row.aiError}</span>}
        {row.trackError && !out && <span className="adm-sub">No track name suggestions: {row.trackError}</span>}
        {out && !row.problem && <span className="adm-sub">Left out of this batch.</span>}
        {!row.problem && (
          <button type="button" className="back-btn abs-review-skip" onClick={() => onChange({ skipped: !row.skipped })}>
            {row.skipped ? "Include again" : "Leave out"}
          </button>
        )}
      </div>
    </li>
  );
}

/** The book's cover, with a way to use another picture instead. It is put on the card after the card is made. */
function PictureChooser({ coverUrl, art, onArt }: { coverUrl: string; art?: File; onArt: (file: File | null) => void }) {
  const input = useRef<HTMLInputElement>(null);
  const [problem, setProblem] = useState("");
  const [url, setUrl] = useState("");
  useEffect(() => {
    if (!art) return setUrl("");
    const made = URL.createObjectURL(art);
    setUrl(made);
    return () => URL.revokeObjectURL(made);
  }, [art]);
  const choose = (file: File | undefined) => {
    if (!file) return;
    const bad = artProblem(file);
    setProblem(bad);
    if (!bad) onArt(file);
  };
  return (
    <>
      <img src={url || coverUrl} alt={art ? "The picture you chose" : "The book's cover"} loading="lazy" className="abs-review-cover" />
      <div className="abs-review-art">
      <input ref={input} type="file" accept={IMAGE_ACCEPT} hidden tabIndex={-1} aria-label="Choose a picture" onChange={(e) => (choose(e.target.files?.[0]), (e.target.value = ""))} />
      <button type="button" className="back-btn" onClick={() => input.current?.click()}>Change picture</button>
      {art && <button type="button" className="back-btn" onClick={() => (setProblem(""), onArt(null))}>Use the book's cover</button>}
      {problem && <p className="form-error" role="alert">{problem}</p>}
      </div>
    </>
  );
}

const previewUrl = (sourceId: string, itemId: string, title: string) =>
  `/api/admin/abs-cards/preview-tracks?source=${encodeURIComponent(sourceId)}&item=${encodeURIComponent(itemId)}&title=${encodeURIComponent(title)}`;

/** Collapsed "Tracks (N)": loads the tracks the card will have when opened, then edits titles and icons. */
function RowTrackEditor({ sourceId, itemId, title, edit, onEdit, suggested }: { sourceId: string; itemId: string; title: string; edit?: RowTracks; onEdit: (next: RowTracks) => void; suggested: Record<string, string> }) {
  // Suggested names are shown open, so they are seen before they are accepted.
  const pending = edit ? pendingTracks(edit, suggested) : [];
  const [open, setOpen] = useState(Object.keys(suggested).length > 0);
  const [loading, setLoading] = useState(false);
  const [problem, setProblem] = useState("");
  const [picking, setPicking] = useState<PreviewTrack | null>(null);

  const latest = useRef(edit);
  latest.current = edit;
  // The title of a one-file book's track follows the book's title: load the tracks again, keeping what was typed.
  const shownTitle = useRef(title);
  useEffect(() => {
    // Not on mount: the tracks came with the suggestions, so one request per book would be wasted.
    if (shownTitle.current === title) return;
    shownTitle.current = title;
    if (!latest.current) return;
    const timer = setTimeout(() => {
      getJson<{ tracks: PreviewTrack[] }>(previewUrl(sourceId, itemId, title)).then(
        (got) => latest.current && onEdit(withLoadedTracks(latest.current, got.tracks)),
        () => {},
      );
    }, 600);
    return () => clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [title]);

  const toggle = async (next: boolean) => {
    setOpen(next);
    if (!next || edit || loading) return;
    setLoading(true);
    setProblem("");
    try {
      const got = await getJson<{ tracks: PreviewTrack[] }>(previewUrl(sourceId, itemId, title));
      onEdit({ loaded: got.tracks, titles: {}, icons: {} });
    } catch (err) {
      setProblem((err as Error).message);
    }
    setLoading(false);
  };

  const pick = async (num: number, choice: IconChoice) => {
    if (!edit) return;
    const icons = { ...edit.icons };
    if (choice.kind === "library") icons[num] = { kind: "library", id: choice.icon.id, url: choice.icon.url } satisfies TrackIconPick;
    else if (choice.kind === "upload") icons[num] = { kind: "upload", file: choice.file, name: choice.file.name };
    else delete icons[num];
    onEdit({ ...edit, icons });
  };

  return (
    <details className="abs-tracks" open={open} onToggle={(e) => { const now = (e.currentTarget as HTMLDetailsElement).open; if (now !== open) void toggle(now); }}>
      <summary>Tracks{edit ? ` (${edit.loaded.length})` : ""}{pending.length > 0 && `, ${pending.length} new ${pending.length === 1 ? "name" : "names"} suggested`}</summary>
      {pending.length > 0 && edit && (
        <button type="button" className="back-btn abs-track-accept" onClick={() => onEdit(applySuggestedTitles(edit, suggested))}>Use suggested names</button>
      )}
      {loading && <p className="adm-sub" role="status">Loading the tracks…</p>}
      {problem && <p className="form-error" role="alert">{problem}</p>}
      {edit && (
        <ol className="abs-track-list">
          {edit.loaded.map((t) => {
            const icon = edit.icons[t.num];
            return (
              <li key={t.num}>
                {(icon?.kind === "library" ? icon.url : !icon && t.iconUrl) ? <img className="track-icon" src={icon?.kind === "library" ? icon.url : (t.iconUrl as string)} alt="" width={32} height={32} /> : <span className="track-icon track-icon-blank" aria-hidden="true" />}
                <input
                  type="text"
                  className="adm-input track-title-input"
                  maxLength={200}
                  aria-label={`Title of track ${t.num}`}
                  placeholder={t.title}
                  value={edit.titles[t.num] ?? ""}
                  onChange={(e) => onEdit({ ...edit, titles: { ...edit.titles, [t.num]: e.target.value } })}
                />
                <button type="button" className="back-btn" aria-label={`Choose icon for ${t.title}`} onClick={() => setPicking(t)}>{icon ? "Change icon" : "Choose icon"}</button>
                {icon?.kind === "upload" && <span className="adm-sub">{icon.name}</span>}
                {(edit.titles[t.num] ?? "").trim() !== "" && (edit.titles[t.num] ?? "").trim() !== t.title && <span className="abs-track-note">Was: {t.title}</span>}
                {pending.includes(t) && <span className="abs-track-note abs-track-suggest">Now: {t.title}. Suggested: {suggested[String(t.num)]}</span>}
              </li>
            );
          })}
        </ol>
      )}
      {picking && <IconPicker trackTitle={picking.title} canRemove={!!edit?.icons[picking.num]} onChoose={(choice) => pick(picking.num, choice)} onClose={() => setPicking(null)} />}
    </details>
  );
}

function ShareRow({ households, choice, onChange }: { households: HouseholdShares[]; choice: HouseholdChoice; onChange: (c: HouseholdChoice) => void }) {
  return (
    <fieldset className="adm-share">
      <legend className="adm-title">Share with</legend>
      <label className="adm-check">
        <input type="checkbox" checked={choice.all} onChange={(e) => onChange(e.target.checked ? everyone : { all: false, ids: [] })} />
        <span>All families</span>
      </label>
      {households.map((h) => (
        <label key={h.id} className="adm-check">
          <input type="checkbox" checked={choice.all || choice.ids.includes(h.id)} disabled={choice.all} onChange={(e) => onChange(toggleHousehold(choice, h.id, e.target.checked))} />
          <span>{h.name}</span>
        </label>
      ))}
    </fieldset>
  );
}

// --- the job ---------------------------------------------------------------------------------

function JobView({ jobId, art, tracks, onNew, onMade, onClose }: { jobId: string; art: ChosenArt; tracks: ChosenTracks; onNew: (id: string) => void; onMade: () => void; onClose: () => void }) {
  const [job, setJob] = useState<ImportJob | null>(null);
  const [problem, setProblem] = useState("");
  const [busy, setBusy] = useState(false);
  const running = job === null || job.status === "running";
  // Picture upload state by book: tried once automatically; failures can be retried by hand.
  const [pics, setPics] = useState<Record<string, "saving" | "done" | string>>({});
  const tried = useRef(new Set<string>());
  // Track titles and icons by book: "saving", "done" or what failed.
  const [trackState, setTrackState] = useState<Record<string, "saving" | "done" | string[]>>({});
  const triedTracks = useRef(new Set<string>());
  const madeRef = useRef(onMade);
  madeRef.current = onMade;

  useEffect(() => {
    if (!running) return;
    let stale = false;
    const poll = () =>
      getJson<ImportJob>(`${BASE}/jobs/${jobId}`).then(
        (next) => {
          if (stale) return;
          setJob(next);
          setProblem("");
          if (next.counts.created > 0) madeRef.current();
        },
        (err: Error) => !stale && setProblem(err.message),
      );
    void poll();
    const timer = setInterval(() => void poll(), 1000);
    return () => {
      stale = true;
      clearInterval(timer);
    };
  }, [jobId, running]);

  const sendPicture = (itemId: string, slug: string, file: File) => {
    tried.current.add(itemId);
    setPics((all) => ({ ...all, [itemId]: "saving" }));
    uploadCardArt(slug, file).then(
      () => setPics((all) => ({ ...all, [itemId]: "done" })),
      (err: Error) => setPics((all) => ({ ...all, [itemId]: err.message || "The picture could not be saved." })),
    );
  };

  const sendTracks = (itemId: string, slug: string, edit: RowTracks) => {
    triedTracks.current.add(itemId);
    setTrackState((all) => ({ ...all, [itemId]: "saving" }));
    void applyTrackEdits(slug, edit).then((failed) => setTrackState((all) => ({ ...all, [itemId]: failed.length ? failed : "done" })));
  };

  useEffect(() => {
    if (!job) return;
    for (const a of artToApply(job.results, art, tried.current)) sendPicture(a.itemId, a.slug, a.file);
    for (const t of tracksToApply(job.results, tracks, triedTracks.current)) sendTracks(t.itemId, t.slug, t.edit);
  }, [job, art, tracks]);

  const act = async (fn: () => Promise<void>) => {
    setBusy(true);
    setProblem("");
    try {
      await fn();
    } catch (err) {
      setProblem((err as Error).message);
    }
    setBusy(false);
  };
  const cancel = () => act(async () => setJob(await sendJson<ImportJob>(`${BASE}/jobs/${jobId}/cancel`, "POST", {})));
  const retry = () => act(async () => onNew((await sendJson<ImportJob>(`${BASE}/jobs`, "POST", retryBody(job as ImportJob))).id));

  const retryable = useMemo(() => (job && job.status !== "running" ? retryBody(job).items.length : 0), [job]);

  return (
    <section className="cc-review" aria-labelledby="cc-making-title">
      <h3 id="cc-making-title" className="cc-col-title">Making cards</h3>
      {problem && <p className="form-error" role="alert">{problem}</p>}
      {!job && !problem && <p className="adm-sub" role="status">Loading…</p>}
      {job && (
        <>
          <ProgressBar percent={percent(job)} label="Making cards" valueText={`${job.done} of ${job.total}`} />
          <p role="status" aria-live="polite">{summary(job)}</p>
          <ul className="abs-results">
            {job.results.map((r) => (
              <li key={r.itemId} className={`abs-result abs-${r.status}`}>
                {r.slug ? <OpenCardLink slug={r.slug} title={r.title || "Open the card"} /> : <strong>{r.title || r.itemId}</strong>}{" "}
                <span className="adm-sub">{r.status === "created" ? `Card ${r.cardId ?? ""} made.` : r.status === "exists" ? "Already a card." : "Not made."} {r.message ?? ""}</span>
                {art[r.itemId] && r.status === "created" && <PictureStatus state={pics[r.itemId]} retry={() => r.slug && sendPicture(r.itemId, r.slug, art[r.itemId])} />}
                {tracks[r.itemId] && r.status === "created" && <TrackStatus state={trackState[r.itemId]} retry={() => r.slug && sendTracks(r.itemId, r.slug, tracks[r.itemId])} />}
                {r.slug && r.status !== "error" && <EditPicture slug={r.slug} />}
              </li>
            ))}
          </ul>
          <div className="abs-select-row">
            {job.status === "running" ? (
              <button type="button" className="back-btn" disabled={busy} onClick={() => void cancel()}>Cancel</button>
            ) : (
              <>
                {retryable > 0 && <button type="button" className="back-btn" disabled={busy} onClick={() => void retry()}>{job.status === "done" ? `Try ${count(retryable, "failed book")} again` : `Make the ${count(retryable, "book")} left`}</button>}
                <button type="button" className="primary-btn" onClick={onClose}>Back to the books</button>
              </>
            )}
          </div>
        </>
      )}
    </section>
  );
}

function PictureStatus({ state, retry }: { state?: string; retry: () => void }) {
  if (!state || state === "saving") return <span className="adm-sub"> Saving your picture…</span>;
  if (state === "done") return <span className="adm-sub"> Your picture is on the card.</span>;
  return (
    <span className="form-error" role="alert">
      {" "}The card was made, but its picture was not saved: {state}{" "}
      <button type="button" className="back-btn" onClick={retry}>Try the picture again</button>
    </span>
  );
}

function TrackStatus({ state, retry }: { state?: "saving" | "done" | string[]; retry: () => void }) {
  if (!state || state === "saving") return <span className="adm-sub"> Saving track titles and icons…</span>;
  if (state === "done") return <span className="adm-sub"> Track titles and icons saved.</span>;
  return (
    <span className="form-error" role="alert">
      {" "}The card was made, but these were not saved: {state.join("; ")}.{" "}
      <button type="button" className="back-btn" onClick={retry}>Try the tracks again</button>
    </span>
  );
}

/** The card's title as a link that opens it in the library. */
function OpenCardLink({ slug, title }: { slug: string; title: string }) {
  const { openCard } = useCards();
  const [problem, setProblem] = useState("");
  return (
    <>
      <button type="button" className="adm-link" onClick={() => openCard(slug).catch((err: Error) => setProblem(err.message))}>{title}</button>
      {problem && <span className="form-error" role="alert"> {problem}</span>}
    </>
  );
}

/** Opens the card in the library; its Edit details has Change art and Make with AI. */
function EditPicture({ slug }: { slug: string }) {
  const { openCard } = useCards();
  const [problem, setProblem] = useState("");
  return (
    <>
      <button type="button" className="back-btn abs-result-edit" onClick={() => openCard(slug).catch((err: Error) => setProblem(err.message))}>Edit picture</button>
      {problem && <span className="form-error" role="alert"> {problem}</span>}
    </>
  );
}
