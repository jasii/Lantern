import { useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent, type DragEvent } from "react";
import { applyDraftCover, artProblem, generateDraftCover } from "../lib/artApi";
import { getJson } from "../lib/api";
import type { DraftPrefill } from "../lib/cardJobs";
import type { CardFacets } from "../lib/cardEdit";
import {
  anyChapters,
  AUDIO_ACCEPT,
  makeBlocker,
  makeBody,
  mergeTracks,
  totalDuration,
  withPrefill,
  type CoverChoice,
  type DetailsForm,
  pieceKey,
  type DraftCover,
  type DraftReply,
  type EditTrack,
  type TrackRef,
} from "../lib/cardsCreate";
import { wantsPicture } from "../lib/cardIcons";
import { arrange, filesInOrder, outputsOf, refsOf, step, unitsOf } from "../lib/cardOrder";
import { anySplit, detailsHint, looksLikeBooks, planBody, soundHint, type PlanPiece } from "../lib/cardSplit";
import { editPiece, expandedByDefault, pictureCounts, pieceName, places, plannedByTrack, withPlanPictures, type PieceChange } from "../lib/cardPieces";
import { APPROVAL_NOTE } from "../lib/addCards";
import { COMMON_LANGUAGES, mergeOptions } from "../lib/combobox";
import { filesFromDrop } from "../upload/files";
import { ConfirmDialog, PageHead, Switch } from "./bits";
import { MakeBar } from "./CardParts";
import { useCards } from "./context";
import { CoverPreview, CoverSheet } from "./CoverSheet";
import { DetailsSheet } from "./DetailsSheet";
import { coverUrl, DRAFTS, sendCover, separateDraft, startMake } from "./draftApi";
import { Making } from "./Making";
import { PicturesRow } from "./PicturesRow";
import { RefreshSwitch } from "./RefreshSwitch";
import { RowBody } from "./rows";
import { TrackList } from "./TrackList";
import { TrackIconPicker } from "./TrackIconPicker";
import { TrackSheet } from "./TrackSheet";
import { UploadRows } from "./UploadRows";
import { usePictures } from "./usePictures";
import { usePlan } from "./usePlan";
import { useUploads } from "./useUploads";

const EMPTY_FORM: DetailsForm = { title: "", author: "", category: "", age: "", language: "", description: "" };

interface Props {
  /** Whether this page is the one on screen. */
  active?: boolean;
  /** Back to the Cards start screen. */
  onLeave: () => void;
  /** A draft that already holds audio (from a free source, or unfinished): its tracks are loaded and the details filled in. */
  preset?: { draftId: string; prefill: DraftPrefill } | null;
  /** Files picked on the start page, to upload here. */
  handed?: File[] | null;
  /** Says those files are taken. */
  onTook?: () => void;
  /** Throw this page's state away and start with an empty card. */
  onReset: () => void;
  /** Whether to load the category and language suggestions, which only the server admin may (who may also make a card for each file). */
  suggestions?: boolean;
  /** New cards wait for the server admin. */
  ask?: boolean;
  /** Says which draft this page holds, so the list of unfinished cards can come back to it, and whether it is uploading. */
  onDraft?: (draftId: string, busy: boolean) => void;
}

type Open = { track: string } | { piece: string; of: string } | "cover" | "details" | null;

/** The card page: audio first, then the cover, title and the rest, and a bar to make the card. */
export function CreateCard({ active = true, preset = null, handed = null, onTook, onLeave, onReset, suggestions = true, ask = false, onDraft }: Props) {
  const { openCard, libraryChanged } = useCards();
  const [draftId, setDraftId] = useState("");
  const draft = useRef("");
  const removed = useRef(new Set<string>());
  const [tracks, setTracks] = useState<EditTrack[]>([]);
  const [cover, setCover] = useState<DraftCover>({ available: false, source: null });
  const [embedded, setEmbedded] = useState(false);
  const [coverChoice, setCoverChoice] = useState<CoverChoice>("auto");
  const [coverVersion, setCoverVersion] = useState(0);
  const [coverProblem, setCoverProblem] = useState("");
  const [coverBusy, setCoverBusy] = useState(false);
  const [form, setForm] = useState<DetailsForm>(EMPTY_FORM);
  const titleTouched = useRef(false);
  const [split, setSplit] = useState(false);
  const [normalise, setNormalise] = useState(false);
  const [podcast, setPodcast] = useState(false);
  const [follow, setFollow] = useState(true);
  const [autoUpdate, setAutoUpdate] = useState(false);
  const [fromNames, setFromNames] = useState(!!preset?.prefill.autoIcons);
  // A draft asks for it once: a later reply must not undo the person turning it off.
  const namesAsked = useRef(!!preset?.prefill.autoIcons);
  const [facets, setFacets] = useState<CardFacets>({ categories: [], languages: [] });
  const [phase, setPhase] = useState<"edit" | "making">("edit");
  const [jobId, setJobId] = useState<string | null>(null);
  const [problem, setProblem] = useState("");
  const [starting, setStarting] = useState(false);
  const [open, setOpen] = useState<Open>(null);
  // The order given to the card's tracks; null while it follows the files.
  const [order, setOrder] = useState<TrackRef[] | null>(null);
  const [opened, setOpened] = useState<Record<string, boolean>>({});
  const [soundOpen, setSoundOpen] = useState(false);
  const [separating, setSeparating] = useState<"ask" | "busy" | null>(null);
  const [over, setOver] = useState(false);
  const files = useRef<HTMLInputElement>(null);
  const folder = useRef<HTMLInputElement>(null);

  // Details the audio came with fill what is still empty.
  const fill = useCallback((p: DraftPrefill | null | undefined) => {
    if (!p) return;
    if (p.autoIcons && !namesAsked.current) {
      namesAsked.current = true;
      setFromNames(true);
    }
    if (p.title) titleTouched.current = true;
    setForm((f) => ({
      ...f,
      title: f.title || p.title || "",
      author: f.author || p.author || "",
      description: f.description || p.description || "",
      language: f.language || p.language || "",
      category: f.category || p.category || "",
      age: f.age || p.age || "",
    }));
  }, []);

  // A copy of a card starts as the original showed. Only the first reply says so, so later edits stand.
  const copied = useRef(false);
  const take = useCallback((reply: DraftReply) => {
    setDraftId(reply.draftId);
    const copy = !copied.current && reply.prefill?.duplicate ? reply.prefill : null;
    if (copy) {
      copied.current = true;
      setOrder(copy.order ?? null);
    }
    setTracks((now) => {
      const merged = mergeTracks(now, reply.tracks, removed.current);
      return copy ? withPrefill(merged, copy) : merged;
    });
    setCover(reply.cover);
    if (reply.podcast !== undefined) setPodcast(reply.podcast);
    if (reply.cover.source === "embedded") setEmbedded(true);
    fill(reply.prefill);
  }, [fill]);

  const { uploads, notice, uploading, addFiles, retry, dismiss } = useUploads(draft, take);

  useEffect(() => {
    if (!suggestions) return;
    let stale = false;
    // Only suggestions: the form works without them.
    getJson<CardFacets>("/api/admin/card-facets").then((f) => !stale && setFacets(f), () => {});
    return () => {
      stale = true;
    };
  }, [suggestions]);

  useEffect(() => onDraft?.(draftId, uploading), [draftId, uploading, onDraft]);

  useEffect(() => {
    if (!handed) return;
    addFiles(handed);
    onTook?.();
  }, [handed, addFiles, onTook]);

  // A draft made elsewhere: fetch its tracks and cover, and fill in what the source knew.
  const [loadingDraft, setLoadingDraft] = useState(!!preset);
  useEffect(() => {
    if (!preset) return;
    let stale = false;
    draft.current = preset.draftId;
    setDraftId(preset.draftId);
    fill(preset.prefill);
    getJson<DraftReply>(`${DRAFTS}/${encodeURIComponent(preset.draftId)}`).then(
      (reply) => {
        if (stale) return;
        take(reply);
        setLoadingDraft(false);
      },
      (err: Error) => {
        if (stale) return;
        setProblem(err.message === "Something went wrong. Try again." ? "That audio is no longer on the server. Find it again to add it." : err.message);
        setLoadingDraft(false);
      },
    );
    return () => {
      stale = true;
    };
  }, [preset, fill, take]);

  const set = (change: Partial<DetailsForm>) => setForm((f) => ({ ...f, ...change }));

  // A card of one file takes that file's title until the person types one. Wait for the last upload: the first file of
  // many says nothing about the card.
  useEffect(() => {
    if (!titleTouched.current && !uploading && tracks.length === 1 && !form.title) setForm((f) => ({ ...f, title: tracks[0].guess }));
  }, [tracks, form.title, uploading]);

  // A page left for another has nothing open over it.
  useEffect(() => {
    if (!active) setOpen(null);
  }, [active]);

  const hasWork = tracks.length > 0 || uploads.length > 0 || !!preset;
  useEffect(() => {
    if (!hasWork || phase !== "edit") return;
    const warn = (e: BeforeUnloadEvent) => e.preventDefault();
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [hasWork, phase]);

  const picked = (e: ChangeEvent<HTMLInputElement>) => {
    addFiles([...(e.target.files ?? [])]);
    e.target.value = "";
  };

  // Files dropped anywhere on the page are added; a dragged track row is not files.
  const hasFiles = (e: DragEvent) => e.dataTransfer.types.includes("Files");
  const dragOver = (e: DragEvent) => {
    if (!hasFiles(e)) return;
    e.preventDefault();
    setOver(true);
  };
  const dropped = (e: DragEvent) => {
    if (!hasFiles(e)) return;
    e.preventDefault();
    setOver(false);
    filesFromDrop(e.dataTransfer, () => true).then(addFiles);
  };

  // --- tracks ------------------------------------------------------------------------------

  const editTrack = (id: string, change: Partial<EditTrack>) => setTracks((all) => all.map((t) => (t.id === id ? { ...t, ...change } : t)));
  const removeTrack = (id: string) => {
    removed.current.add(id);
    setTracks((all) => all.filter((t) => t.id !== id));
    setOpen(null);
  };
  const openTrack = useCallback((id: string) => setOpen({ track: id }), []);
  const changePiece = useCallback(
    (trackId: string, at: PlanPiece, change: PieceChange) => setTracks((all) => all.map((t) => (t.id === trackId ? { ...t, pieces: editPiece(t.pieces, at, change) } : t))),
    [],
  );
  const namePiece = useCallback((trackId: string, at: PlanPiece, title: string) => changePiece(trackId, at, { title }), [changePiece]);
  const pickPiece = useCallback((trackId: string, key: string) => setOpen({ of: trackId, piece: key }), []);
  const toggleSplit = useCallback((id: string, now: boolean) => setOpened((o) => ({ ...o, [id]: now })), []);

  const chapters = anyChapters(tracks);
  const splitChapters = split && chapters;
  const splitting = anySplit(tracks, splitChapters);
  // The last plan's pieces: the edits to keep when there are too many to send.
  const current = useRef<ReadonlySet<string>>(new Set());
  const { plan, problem: planProblem } = usePlan(draftId, splitting && tracks.length && phase === "edit" ? planBody(tracks, splitChapters, fromNames, current.current, order) : null);
  const planned = useMemo(() => plannedByTrack(plan), [plan]);
  current.current = useMemo(() => new Set(plan?.tracks.map(pieceKey)), [plan]);

  // Whole tracks are matched in the order they are on the card, as the server does.
  const wanted = useMemo(() => wantsPicture(order ? filesInOrder(tracks, order) : tracks, splitChapters), [tracks, order, splitChapters]);
  const pictures = usePictures(fromNames && phase === "edit", wanted);
  const matched = useMemo(
    () => (fromNames ? withPlanPictures(tracks, splitChapters, planned, pictures.shown) : pictures.shown),
    [fromNames, tracks, splitChapters, planned, pictures.shown],
  );
  const at = places(tracks, splitChapters, planned);
  const counts = pictureCounts(tracks, at, matched);
  const list = arrange(outputsOf(tracks, at), order);

  // With nothing split the files are the tracks, so their own order says it all.
  useEffect(() => {
    if (splitting || !order) return;
    setTracks((all) => filesInOrder(all, order));
    setOrder(null);
  }, [splitting, order]);

  const arrangeTracks = (keys: string[]) => {
    const refs = refsOf(list, keys);
    if (list.some((o) => !o.whole)) return setOrder(refs);
    setTracks((all) => filesInOrder(all, refs));
    setOrder(null);
  };

  // --- cover -------------------------------------------------------------------------------

  const chooseCover = async (file: File) => {
    if (!draft.current) return;
    const bad = artProblem(file);
    setCoverProblem(bad);
    if (bad) return;
    setCoverBusy(true);
    try {
      await sendCover(draft.current, file);
      setCover((c) => ({ ...c, available: true, source: "upload", from: null, upload: true }));
      setCoverChoice("upload");
      setCoverVersion((v) => v + 1);
    } catch (err) {
      setCoverProblem((err as Error).message);
    }
    setCoverBusy(false);
  };

  const maker = {
    generate: (extra: string) => generateDraftCover(draft.current, form, extra),
    apply: async (previewId: string) => {
      const reply = await applyDraftCover(draft.current, previewId);
      setCover(reply.cover);
      setCoverChoice("ai");
      setCoverVersion((v) => v + 1);
    },
  };

  // --- making ------------------------------------------------------------------------------

  const blocker = makeBlocker({ title: form.title, tracks: tracks.length, uploading });
  const make = async () => {
    if (blocker || !draft.current) return;
    setStarting(true);
    setProblem("");
    try {
      const { jobId: id } = await startMake(draft.current, makeBody(form, tracks, { splitChapters, normalise, cover: coverChoice, followPodcast: podcast ? follow && !splitting : undefined, autoUpdate, autoIcons: fromNames, current: current.current, order }));
      setJobId(id);
      setPhase("making");
    } catch (err) {
      const message = (err as Error).message;
      setProblem(message);
      // The server's "Only whole episodes can be refreshed later.": show the switch that turns it off.
      if (/whole episodes/i.test(message)) setSoundOpen(true);
    }
    setStarting(false);
  };

  const separate = async () => {
    setSeparating("busy");
    setProblem("");
    try {
      await separateDraft(draft.current, fromNames);
      onReset();
      onLeave();
    } catch (err) {
      setProblem((err as Error).message);
      setSeparating(null);
    }
  };

  const categories = useMemo(() => mergeOptions(facets.categories), [facets]);
  const languages = useMemo(() => mergeOptions(facets.languages, COMMON_LANGUAGES), [facets]);
  const total = totalDuration(tracks);

  if (phase === "making" && jobId) {
    return (
      <Making
        jobId={jobId}
        title={form.title.trim()}
        onBack={() => setPhase("edit")}
        onLeave={onLeave}
        onAnother={onReset}
        openCard={openCard}
        onMade={libraryChanged}
      />
    );
  }

  const url = draftId ? coverUrl(draftId, coverVersion) : "";
  const openIndex = typeof open === "object" && open && "track" in open ? tracks.findIndex((t) => t.id === open.track) : -1;
  // The piece whose icon is being picked, while the plan still has it.
  const pickingAt = typeof open === "object" && open && "piece" in open ? open : null;
  const pickingFile = pickingAt ? tracks.findIndex((t) => t.id === pickingAt.of) : -1;
  const pickingIndex = list.findIndex((o) => o.trackId === pickingAt?.of && !!o.piece && pieceKey(o.piece) === pickingAt.piece);
  const picking = list[pickingIndex]?.piece ?? null;
  const pickingEdit = picking ? tracks[pickingFile].pieces?.[pieceKey(picking)] : undefined;
  // A whole file's place among the card's tracks, which its page can change.
  const place = list.findIndex((o) => o.whole && o.trackId === tracks[openIndex]?.id);
  const moveOpen = (by: -1 | 1) => {
    const next = step(unitsOf(list, "track", (id, pieces) => expandedByDefault(opened[id], pieces)), list[place].key, by);
    if (next) arrangeTracks(next);
  };
  // Only once someone could expect the button to work.
  const why = problem || planProblem || (tracks.length ? blocker : "");

  return (
    <div className={`cc-create cc-card-page${over ? " is-over" : ""}`} onDragOver={dragOver} onDragLeave={(e) => !e.currentTarget.contains(e.relatedTarget as Node | null) && setOver(false)} onDrop={dropped}>
      <PageHead title="New card" />
      {ask && <p className="cc-approval-note">{APPROVAL_NOTE}</p>}

      <div className="cc-columns">
        <div className="cc-col">
          <div className="cc-top">
            <button type="button" className="cc-cover-btn" onClick={() => setOpen("cover")} aria-label="Change the cover">
              <span className="cc-cover-art">
                <CoverPreview choice={coverChoice} cover={cover} url={url} title={form.title} />
              </span>
              <span className="cc-cover-change" aria-hidden="true">Change</span>
            </button>
            <div className="cc-fields">
              <label className="cc-field">
                <span className="cc-label">Title <span className="cc-req">(required)</span></span>
                <input type="text" className="adm-input" required aria-required="true" maxLength={200} value={form.title} onChange={(e) => ((titleTouched.current = true), set({ title: e.target.value }))} />
              </label>
              <label className="cc-field">
                <span className="cc-label">Author</span>
                <input type="text" className="adm-input" maxLength={300} value={form.author} onChange={(e) => set({ author: e.target.value })} />
              </label>
            </div>
          </div>

          <div className="cc-box">
            <button type="button" className="cc-row" onClick={() => setOpen("details")}>
              <RowBody icon="details" title="Details" hint={detailsHint(form)} />
            </button>
            <button type="button" className={`cc-row${soundOpen ? " is-open" : ""}`} aria-expanded={soundOpen} onClick={() => setSoundOpen((o) => !o)}>
              <RowBody icon="sound" title="Sound and splitting" hint={soundHint({ normalise, splitChapters, ownSplits: tracks.filter((t) => t.split).length })} />
            </button>
            {soundOpen && (
              <div className="cc-options">
                <Switch checked={normalise} onChange={setNormalise} label="Even out loudness" hint="Makes quiet and loud tracks closer in volume. Long audio can take several minutes per track." />
                {chapters && (
                  <Switch
                    checked={split}
                    onChange={setSplit}
                    label="Split by chapters"
                    hint={split ? "A file with chapters becomes one track per chapter, and long tracks are cut into parts. Icons then follow each track's place." : "Keep each file as one track."}
                  />
                )}
                {podcast && <RefreshSwitch checked={follow} auto={autoUpdate} splitting={splitting} onChange={setFollow} onAuto={setAutoUpdate} />}
              </div>
            )}
            <PicturesRow on={fromNames} onChange={setFromNames} ready={wanted.length ? pictures.ready : !!plan} found={counts.found} of={counts.of} failed={pictures.failed} onRetry={pictures.retry} />
          </div>

          {suggestions && !podcast && !uploading && looksLikeBooks(tracks, removed.current.size) && (
            <div className="cc-box cc-books-row">
              <p>These look like separate books</p>
              <button type="button" className="back-btn" onClick={() => setSeparating("ask")}>Make a card for each</button>
            </div>
          )}
        </div>

        <section className="cc-col" aria-labelledby="cc-tracks-title">
          <div className="cc-tracks-head">
            <h3 id="cc-tracks-title" className="cc-group-title">Tracks</h3>
            <button type="button" className="adm-link cc-link" onClick={() => folder.current?.click()}>Add a folder</button>
            <button type="button" className="back-btn" onClick={() => files.current?.click()}>Add audio</button>
          </div>
          <input ref={files} type="file" accept={AUDIO_ACCEPT} multiple hidden tabIndex={-1} aria-label="Choose audio files" onChange={picked} />
          <input ref={folder} type="file" multiple hidden tabIndex={-1} aria-label="Choose a folder of audio" onChange={picked} {...{ webkitdirectory: "" }} />
          {notice && <p className="cc-note" role="status">{notice}</p>}
          {loadingDraft && <p className="cc-loading" role="status">Loading the audio…</p>}
          <UploadRows uploads={uploads} onRetry={retry} onDismiss={dismiss} onSeeUnfinished={onLeave} />
          {tracks.length > 0 ? (
            <TrackList
              draftId={draftId}
              tracks={tracks}
              splitChapters={splitChapters}
              planned={planned}
              order={order}
              matched={matched}
              fromNames={fromNames}
              active={active}
              opened={opened}
              onToggle={toggleSplit}
              onPieceName={namePiece}
              onPickPiece={pickPiece}
              onOpen={openTrack}
              onArrange={arrangeTracks}
            />
          ) : (
            !loadingDraft && !uploads.length && (
              <div className="cc-box cc-empty-tracks">
                <p>No audio yet. Add files or a .zip, or drop them here.</p>
                <button type="button" className="primary-btn" onClick={() => files.current?.click()}>Add audio</button>
              </div>
            )
          )}
        </section>
      </div>

      <MakeBar
        count={splitting && plan ? plan.total : tracks.length}
        seconds={total}
        why={why}
        failed={!!(problem || planProblem)}
        disabled={!!blocker}
        starting={starting}
        onMake={() => void make()}
      />

      {openIndex >= 0 && (
        <TrackSheet
          draftId={draftId}
          track={tracks[openIndex]}
          index={Math.max(place, 0)}
          count={list.length}
          splitChapters={splitChapters}
          pieces={planned.get(tracks[openIndex].id)?.length ?? 0}
          fromNames={fromNames}
          matched={matched.get(tracks[openIndex].id)}
          onEdit={(change) => editTrack(tracks[openIndex].id, change)}
          onMove={(to) => moveOpen(to < place ? -1 : 1)}
          onRemove={() => removeTrack(tracks[openIndex].id)}
          onReply={take}
          onClose={() => setOpen(null)}
        />
      )}
      {open === "cover" && (
        <CoverSheet choice={coverChoice} cover={cover} url={url} title={form.title} embedded={cover.embedded ?? embedded} canUpload={!!draftId} busy={coverBusy} problem={coverProblem} admin={suggestions} maker={maker} onChoose={setCoverChoice} onFile={(file) => void chooseCover(file)} onClose={() => setOpen(null)} />
      )}
      {open === "details" && <DetailsSheet form={form} onChange={set} categories={categories} languages={languages} onClose={() => setOpen(null)} />}
      {picking && (
        <TrackIconPicker
          trackTitle={pieceName(picking, pickingEdit)}
          position={pickingIndex + 1}
          iconNum={pickingEdit?.iconNum ?? null}
          picture={pickingEdit?.iconId ? { id: pickingEdit.iconId, url: pickingEdit.iconUrl ?? "" } : null}
          fromNames={fromNames}
          onChoose={(icon) => changePiece(tracks[pickingFile].id, picking, { icon })}
          onClose={() => setOpen(null)}
        />
      )}
      {separating && (
        <ConfirmDialog title="Make a card for each?" confirm="Make cards" cancel="Cancel" busy={separating === "busy"} onConfirm={() => void separate()} onCancel={() => setSeparating(null)}>
          Each of the {tracks.length} files becomes its own unfinished card. What you typed here is not copied to them.
        </ConfirmDialog>
      )}
    </div>
  );
}
