import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { coverDownloadName, DEFAULT_ICON, infoRows, resumePoint, thumbOf, titleOf, upNextLabel } from "../lib/cards";
import { formatTime } from "../lib/format";
import type { Card } from "../lib/types";
import { OfflineButton } from "../offline/OfflineButton";
import { usePlayer } from "../player/PlayerContext";
import { ShareWith } from "../admin/ShareWith";
import { Combobox } from "../components/Combobox";
import { ArchiveDownload } from "../components/ArchiveDownload";
import { ArtControls } from "../components/ArtControls";
import { ExportDialog } from "../components/ExportDialog";
import { CloseIcon } from "../components/Icons";
import { TrackIcons } from "../components/TrackIcons";
import { getJson } from "../lib/api";
import { applyCardArt, generateCardArt, resetCardArt, uploadCardArt } from "../lib/artApi";
import { canRearrange, draftOf, draftProblem, mustDuplicateToRearrange, orderChanged, saveCardDetails, saveTrackOrder, saveTrackTitles, trackDraftOf, type CardDraft, type CardFacets, type TrackDraft } from "../lib/cardEdit";
import { COMMON_LANGUAGES, mergeOptions } from "../lib/combobox";
import { categoryClass } from "../lib/theme";
import { DuplicateCard } from "./duplicate";
import { PodcastRows } from "./PodcastRows";
import { TrackOrderHead } from "./TrackOrderHead";
import { ShelfButton, ShelfToast } from "./ShelfButton";
import type { TileActions } from "./CardTile";

/** `onClose(false)` means focus is being moved elsewhere, so the opener should not take it back. */
type Props = TileActions & {
  card: Card;
  onClose: (restoreFocus: boolean) => void;
  /** Details only: no Play, Up Next, offline, edit, share or export (a child's "More books"). */
  detailsOnly?: boolean;
};

/** Cover, description and details of one card, in a modal dialog with Play and Up Next. */
export function CardInfo({ card: shown, onClose, onOpen, onToggleUpNext, serverAdmin = false, onEdited, detailsOnly = false }: Props) {
  const dialog = useRef<HTMLDialogElement>(null);
  const player = usePlayer();
  const restoreFocus = useRef(true);
  // The details just saved, shown at once while the library loads the new copy.
  const [saved, setSaved] = useState<Card["card"] | null>(null);
  // New art and track icons, shown at once as well.
  const [artChange, setArtChange] = useState<Pick<Card, "coverUrl" | "thumbUrl" | "tracks"> | null>(null);
  // Whether edits show, as the server's latest answer had it; null until something is saved here.
  const [editsNow, setEditsNow] = useState<boolean | null>(null);
  const card = useMemo(() => {
    const withMeta = saved ? { ...shown, card: { ...shown.card, ...saved } } : shown;
    const withArt = artChange ? { ...withMeta, ...artChange } : withMeta;
    return editsNow === null ? withArt : { ...withArt, hasEdits: editsNow };
  }, [shown, saved, artChange, editsNow]);
  const absCard = card.source === "audiobookshelf";
  const [exporting, setExporting] = useState(false);
  const [viewingPhoto, setViewingPhoto] = useState(false);
  const coverTrigger = useRef<HTMLButtonElement>(null);
  const title = titleOf(card);
  const meta = card.card;
  const [editing, setEditing] = useState(false);

  useEffect(() => dialog.current?.showModal(), []);
  // A drag let go over the backdrop is a click on the dialog too: only a press that began there closes it.
  const pressedBackdrop = useRef(false);
  // Closed first, so the page that opens next has the screen.
  const leave = () => {
    restoreFocus.current = false;
    dialog.current?.close();
  };

  const play = () => {
    const { index, position } = resumePoint(card);
    if (player.card?.slug !== card.slug) player.load(card, index, { autoplay: true, position });
    else if (!player.playing) player.toggle();
    restoreFocus.current = false;
    dialog.current?.close();
    onOpen(card.slug);
    // The player view is already mounted; give its heading focus once the view has switched.
    requestAnimationFrame(() => document.querySelector<HTMLElement>("h1.view-title")?.focus());
  };

  const category = meta?.Category?.trim();

  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog info-modal"
      aria-labelledby={`info-title-${card.slug}`}
      onClose={() => onClose(restoreFocus.current)}
      onPointerDown={(e) => (pressedBackdrop.current = e.target === dialog.current)}
      onClick={(e) => e.target === dialog.current && pressedBackdrop.current && dialog.current?.close()}
    >
      <button type="button" className="info-close" aria-label="Close" onClick={() => dialog.current?.close()}>
        <CloseIcon />
      </button>
      {editing ? (
        <EditForm
          card={card}
          titleId={`info-title-${card.slug}`}
          onCancel={() => setEditing(false)}
          onAnswer={(next) => setEditsNow(!!next.hasEdits)}
          onCardChanged={(next) => {
            setArtChange({ coverUrl: next.coverUrl, thumbUrl: next.thumbUrl, tracks: next.tracks });
            onEdited?.();
          }}
          onDetails={(meta) => {
            setSaved(meta);
            onEdited?.();
          }}
          onOrdered={(next, order) => {
            setArtChange({ coverUrl: next.coverUrl, thumbUrl: next.thumbUrl, tracks: next.tracks });
            player.reordered(next, order);
          }}
          onLeave={leave}
          onSaved={(next) => {
            setSaved(next);
            setEditing(false);
            onEdited?.();
          }}
        />
      ) : (
        <>
          <div className="info-head">
            {card.coverUrl ? (
              <button
                ref={coverTrigger}
                type="button"
                className="info-cover-btn"
                aria-label={`View full-size cover for ${title}`}
                title="View full-size cover"
                onClick={() => setViewingPhoto(true)}
              >
                <img className="info-cover" src={thumbOf(card)} alt="" />
              </button>
            ) : (
              <img className="info-cover" src={DEFAULT_ICON} alt="" />
            )}
            <div className="info-head-text">
              <h2 id={`info-title-${card.slug}`}>{title}</h2>
              {meta?.Author && <p className="info-author">{meta.Author}</p>}
              {category && <span className={`category-pill ${categoryClass(category)}`}>{category}</span>}
            </div>
          </div>
          <p className="info-description">{meta?.Description?.trim() || "No description."}</p>
          <dl className="info-details">
            {infoRows(card)
              .filter(({ label }) => label !== "Author" && label !== "Category")
              .map(({ label, value, parentOnly }) => (
                <div key={label} className={parentOnly ? "parent-only" : undefined}>
                  <dt>{label}</dt>
                  <dd>{value}</dd>
                </div>
              ))}
          </dl>
        </>
      )}
      {card.tracks.length > 0 && !editing && (
        <details className="info-tracks">
          <summary>Tracks</summary>
          <ol>
            {card.tracks.map((t) => (
              <li key={t.num}>
                <span>{t.title}</span>
                <span>{formatTime(t.duration)}</span>
              </li>
            ))}
          </ol>
        </details>
      )}
      {serverAdmin && !detailsOnly && !editing && <ShareWith target={{ kind: "card", id: card.slug }} />}
      {!editing && !detailsOnly && (
        <div className="info-actions">
          <button type="button" className="card-open-btn" onClick={play}>Play</button>
          <button type="button" className="back-btn" onClick={() => onToggleUpNext(card)}>{upNextLabel(card)}</button>
          <ShelfButton card={card} text />
          <OfflineButton slug={card.slug} />
          {card.coverUrl && (
            <>
              <button type="button" className="back-btn" onClick={() => setViewingPhoto(true)}>View full cover</button>
              <a className="back-btn parent-only" href={card.coverUrl} download={coverDownloadName(card)}>Download cover</a>
            </>
          )}
          {card.downloadUrl && (
            <ArchiveDownload card={card} className="back-btn">Download .7z</ArchiveDownload>
          )}
          {/* An Audiobookshelf book has no file yet: the dialog makes one, then downloads it. */}
          {serverAdmin && absCard && <button type="button" className="back-btn" onClick={() => setExporting(true)}>Download .7z</button>}
          {serverAdmin && <button type="button" className="back-btn" onClick={() => setEditing(true)}>Edit details</button>}
          <DuplicateCard slug={card.slug} onLeave={leave} />
          {serverAdmin && (
            <PodcastRows
              slug={card.slug}
              onRefreshed={() => {
                // What was changed here belongs to the old card.
                setSaved(null);
                setArtChange(null);
                setEditsNow(null);
                onEdited?.();
              }}
            />
          )}
        </div>
      )}
      {!detailsOnly && <ShelfToast />}
      {viewingPhoto && card.coverUrl && (
        <CoverLightbox
          src={card.coverUrl}
          title={title}
          downloadName={coverDownloadName(card)}
          onClose={() => {
            setViewingPhoto(false);
            coverTrigger.current?.focus();
          }}
        />
      )}
      {exporting && <ExportDialog slug={card.slug} onClose={() => setExporting(false)} />}
    </dialog>
  );
}

/** The server admin's form for a card's title, author, category, age, language and description. */
function EditForm({ card, titleId, onCancel, onSaved, onCardChanged, onDetails, onOrdered, onLeave, onAnswer }: { card: Card; titleId: string; onCancel: () => void; onSaved: (meta: Card["card"]) => void; onCardChanged: (next: Card) => void; /** The details were saved, though the order after them was not. */ onDetails: (meta: Card["card"]) => void; onOrdered: (next: Card, order: number[]) => void; onLeave: () => void; /** Each card the server answers a save with. */ onAnswer: (next: Card) => void }) {
  const before = useMemo(() => draftOf(card), [card]);
  const [draft, setDraft] = useState<CardDraft>(before);
  const [trackDraft, setTrackDraft] = useState<TrackDraft>(() => trackDraftOf(card));
  const [facets, setFacets] = useState<CardFacets>({ categories: [], languages: [] });
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  // The tracks by their numbers as the server knows them, in the order being set; and when the card's order last changed.
  const [order, setOrder] = useState(() => card.tracks.map((t) => t.num));
  const changedAt = useRef(card.card?.TracksChangedAt);
  const [unlocked, setUnlocked] = useState(false);
  const [ordering, setOrdering] = useState(false);
  const sortable = canRearrange(card);
  const set = (change: Partial<CardDraft>) => setDraft((d) => ({ ...d, ...change }));
  const categories = useMemo(() => mergeOptions(facets.categories), [facets]);
  const languages = useMemo(() => mergeOptions(facets.languages, COMMON_LANGUAGES), [facets]);

  useEffect(() => {
    let stale = false;
    // Only suggestions: the form works without them.
    getJson<CardFacets>("/api/admin/card-facets").then((f) => !stale && setFacets(f), () => {});
    return () => {
      stale = true;
    };
  }, []);

  // Art and icon changes are saved as soon as they are made.
  const changed = (next: Card) => {
    onAnswer(next);
    onCardChanged(next);
  };

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    const problem = draftProblem(draft);
    if (problem) return setError(problem);
    setBusy(true);
    setError("");
    try {
      const meta = await saveCardDetails(card.slug, before, draft, onAnswer);
      const renamed = await saveTrackTitles(card, trackDraft);
      if (renamed) {
        onAnswer(renamed);
        onCardChanged(renamed);
      }
      if (orderChanged(order)) {
        setOrdering(true);
        let next: Card;
        try {
          next = await saveTrackOrder(card.slug, order, changedAt.current);
        } catch (err) {
          if (meta) onDetails(meta);
          setOrdering(false);
          throw new Error(`The new order was not saved. ${(err as Error).message}`);
        }
        onAnswer(next);
        onOrdered(next, order);
        onSaved(next.card);
      } else if (meta || renamed) onSaved(meta ?? {});
      else onCancel(); // nothing changed
    } catch (err) {
      setError((err as Error).message);
      setBusy(false);
    }
  };

  return (
    <form className="info-edit" onSubmit={(e) => void submit(e)} aria-busy={busy}>
      <h2 id={titleId}>Edit details</h2>
      <fieldset className="info-edit-fields" disabled={busy}>
        <label><span>Title</span><input type="text" className="adm-input" maxLength={200} required value={draft.title} onChange={(e) => set({ title: e.target.value })} /></label>
        <label><span>Author</span><input type="text" className="adm-input" maxLength={200} value={draft.author} onChange={(e) => set({ author: e.target.value })} /></label>
        <div className="info-edit-line">
          <Combobox label="Category" value={draft.category} onChange={(category) => set({ category })} options={categories} maxLength={200} />
          <label><span>Age</span><input type="text" className="adm-input" maxLength={200} placeholder="4-7" value={draft.age} onChange={(e) => set({ age: e.target.value })} /></label>
        </div>
        <Combobox label="Language" value={draft.language} onChange={(language) => set({ language })} options={languages} maxLength={200} placeholder="English" />
        <label><span>Description</span><textarea className="adm-input info-edit-desc" rows={5} maxLength={5000} value={draft.description} onChange={(e) => set({ description: e.target.value })} /></label>
      </fieldset>
      <ArtControls
        what="card"
        coverUrl={card.thumbUrl || card.coverUrl}
        upload={async (file) => changed((await uploadCardArt(card.slug, file)).card)}
        reset={async () => changed((await resetCardArt(card.slug)).card)}
        ai={{
          generate: (extra) => generateCardArt(card.slug, extra),
          apply: async (previewId) => changed((await applyCardArt(card.slug, previewId)).card),
        }}
      />
      <fieldset className="info-edit-tracks" disabled={busy}>
        <TrackIcons
          card={card}
          titles={trackDraft}
          onTitles={setTrackDraft}
          onChanged={changed}
          order={sortable ? order : undefined}
          onOrder={sortable && unlocked && !busy ? setOrder : undefined}
          head={
            sortable ? (
              <TrackOrderHead unlocked={unlocked} changed={orderChanged(order)} onToggle={() => setUnlocked((u) => !u)} onReset={() => setOrder(card.tracks.map((t) => t.num))} />
            ) : (
              mustDuplicateToRearrange(card) && (
                <div className="info-order">
                  <p className="cc-hint">To change the order, duplicate this card first.</p>
                  <DuplicateCard slug={card.slug} label="Duplicate" onLeave={onLeave} />
                </div>
              )
            )
          }
        />
      </fieldset>
      {ordering && <p className="sr-only" role="status">Saving the new order…</p>}
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="info-actions">
        <button type="submit" className="card-open-btn" disabled={busy}>{ordering ? "Saving the new order…" : busy ? "Saving…" : "Save"}</button>
        <button type="button" className="back-btn" disabled={busy} onClick={onCancel}>Cancel</button>
      </div>
    </form>
  );
}

/** Full-resolution cover viewer dialog opened from the card info modal. */
function CoverLightbox({ src, title, downloadName, onClose }: { src: string; title: string; downloadName: string; onClose: () => void }) {
  const lightbox = useRef<HTMLDialogElement>(null);
  useEffect(() => lightbox.current?.showModal(), []);

  return (
    <dialog
      ref={lightbox}
      className="panel adm-dialog cover-lightbox"
      aria-label={`Full-resolution cover for ${title}`}
      onClose={(e) => {
        e.stopPropagation();
        onClose();
      }}
      onCancel={(e) => {
        e.stopPropagation();
      }}
      onClick={(e) => {
        if (e.target === lightbox.current) lightbox.current?.close();
      }}
    >
      <button type="button" className="info-close" aria-label="Close full cover" onClick={() => lightbox.current?.close()}>
        <CloseIcon />
      </button>
      <h2 className="cover-lightbox-title">{title}</h2>
      <img className="cover-lightbox-img" src={src} alt={`Full-resolution cover for ${title}`} />
      <div className="cover-lightbox-actions">
        <a className="primary-btn parent-only" href={src} download={downloadName}>Download full photo</a>
        <button type="button" className="back-btn" onClick={() => lightbox.current?.close()}>Close</button>
      </div>
    </dialog>
  );
}
