import { useCallback, useEffect, useRef, useState } from "react";
import type { CardsPage } from "../app/route";
import type { Navigate } from "../app/useRouter";
import type { DraftPrefill } from "../lib/cardJobs";
import { ChipStrip } from "../components/ChipStrip";
import { APPROVAL_NOTE, cardsPagesFor, type AddCards } from "../lib/addCards";
import type { Card } from "../lib/types";
import { ArchiveUpload } from "./ArchiveUpload";
import { CardsContext } from "./context";
import { CreateCard } from "./CreateCard";
import { ImportView } from "./ImportView";
import { JobsStrip } from "./JobsStrip";
import { OriginalCardView } from "./OriginalCardView";
import { PodcastsView } from "./PodcastsView";
import { PrintView } from "./PrintView";
import { SentCards } from "./SentCards";
import { SourcesView } from "./SourcesView";
import { StartRows } from "./StartRows";
import { UnfinishedCards } from "./UnfinishedCards";
import { useYoutube } from "./useYoutube";
import type { WaitingCards } from "./useWaitingCards";
import { WaitingPanel } from "./WaitingPanel";
import { YoutubeView } from "./YoutubeView";

interface Props {
  active: boolean;
  page: CardsPage;
  cards: Card[];
  navigate: Navigate;
  openCard: (slug: string) => Promise<void>;
  libraryChanged: () => void;
  /** The server admin gets every page; a parent only the two ways to add a card. */
  admin: boolean;
  mode: AddCards;
  /** Cards waiting for the server admin; unused for a parent. */
  waiting: WaitingCards;
  /** A draft made from elsewhere (a copy of a card), to open on the card page. */
  review?: { draftId: string; prefill: DraftPrefill } | null;
  onReviewTaken?: () => void;
}

/** The bar across the top: the start screen, then each way to make a card. */
const PAGES: { label: string; page: CardsPage }[] = [
  { label: "All", page: "" },
  { label: "Files", page: "create" },
  { label: "Free stories", page: "sources" },
  { label: "Podcasts", page: "podcasts" },
  { label: "YouTube", page: "youtube" },
  { label: "Audiobookshelf", page: "import" },
  { label: "Original card", page: "original" },
  { label: "Print covers", page: "print" },
];

/** The server admin's place to make cards: a start screen with the ways to make one, and a page for each. */
// Parents who may add cards come here too, for fewer ways and the list of what they sent.
export default function CardsView({ active, page, cards, navigate, openCard, libraryChanged, admin, mode, waiting, review = null, onReviewTaken }: Props) {
  const allowed = cardsPagesFor(admin);
  const ask = !admin && mode === "ask";
  // YouTube is offered only where the server has it set up.
  const youtube = useYoutube(active && admin && (page === "" || page === "youtube"));
  const hasYoutube = admin && !!youtube.status?.configured;
  // Bumped when a job ends or a draft goes, so the lists on the start screen ask again.
  const [revision, setRevision] = useState(0);
  const [stripDrafts, setStripDrafts] = useState("");
  const changed = useCallback(() => setRevision((r) => r + 1), []);
  // The draft the card page holds now, and whether it is still sending files to it.
  const openDraft = useRef("");
  const openBusy = useRef(false);
  const noteDraft = useCallback((id: string, busy: boolean) => {
    openDraft.current = id;
    openBusy.current = busy;
  }, []);
  // Files picked on the start page, on their way to the card page.
  const [handed, setHanded] = useState<File[] | null>(null);
  const took = useCallback(() => setHanded(null), []);
  // Pages stay mounted once opened, so a half-made card or a ticked list is still there after a detour.
  const [seen, setSeen] = useState({ create: false, import: false, sources: false, podcasts: false, youtube: false, original: false, print: false });
  if (active && page && !seen[page]) setSeen({ ...seen, [page]: true });
  // Bumped to throw the Create page away (after a card is made, or when it is discarded).
  const [createKey, setCreateKey] = useState(0);
  // A draft that a free source made, or an unfinished one, to open on the card page.
  const [preset, setPreset] = useState<{ draftId: string; prefill: DraftPrefill } | null>(null);

  const go = (next: CardsPage) => {
    navigate({ cardsPage: next });
    window.scrollTo(0, 0);
  };

  const newCard = () => {
    openDraft.current = "";
    openBusy.current = false;
    setPreset(null);
    setCreateKey((k) => k + 1);
  };

  // A new card with these files. A page still uploading takes them itself, so that nothing it was sending is lost
  // from view; any other card left there stays under Unfinished cards.
  const startFiles = (files: File[]) => {
    if (!openBusy.current) newCard();
    setHanded(files);
    setSeen((s) => ({ ...s, create: true }));
    go("create");
  };

  const reviewDraft = (draftId: string, prefill: DraftPrefill) => {
    setPreset({ draftId, prefill });
    setCreateKey((k) => k + 1);
    setSeen((s) => ({ ...s, create: true }));
    go("create");
  };

  useEffect(() => {
    if (!review) return;
    reviewDraft(review.draftId, review.prefill);
    onReviewTaken?.();
  }, [review]);

  return (
    <CardsContext.Provider value={{ openCard, libraryChanged }}>
      <section hidden={!active} inert={!active} className="cc-view">
        <div className="adm-bar-row tab-bar panel">
          <ChipStrip as="nav" className="adm-tabs" aria-label="Cards pages" selected={`${active} ${page} ${hasYoutube}`}>
            {PAGES.filter((p) => allowed.includes(p.page) && (p.page !== "youtube" || hasYoutube)).map((p) => (
              <a
                key={p.page}
                href={`#/cards${p.page && `/${p.page}`}`}
                className={`chip-btn${p.page === page ? " active" : ""}`}
                aria-current={p.page === page ? "page" : undefined}
                onClick={(e) => (e.preventDefault(), go(p.page))}
              >
                {p.label}
                {p.page === "" && admin && !!waiting.list?.length && <> <span className="adm-badge">{waiting.list.length}<span className="sr-only"> waiting</span></span></>}
              </a>
            ))}
          </ChipStrip>
        </div>
        <div hidden={page !== ""}>
          {admin && <WaitingPanel active={active && page === ""} waiting={waiting} libraryChanged={libraryChanged} />}
          {ask && <p className="cc-approval-note">{APPROVAL_NOTE}</p>}
          <JobsStrip active={active && page === ""} onSeeImport={() => go("import")} onReviewDraft={reviewDraft} onSettled={changed} onDrafts={setStripDrafts} />
          <UnfinishedCards
            active={active && page === ""}
            revision={revision}
            elsewhere={stripDrafts}
            onContinue={(draftId) => (draftId === openDraft.current ? go("create") : reviewDraft(draftId, {}))}
            onDiscarded={(draftId) => {
              if (draftId === openDraft.current) newCard();
            }}
          />
          <StartRows allowed={allowed} admin={admin} onFiles={startFiles} onPage={go} archive={admin && <ArchiveUpload />} youtube={hasYoutube} />
          {!admin && <SentCards active={active && page === ""} revision={revision} />}
        </div>
        {seen.create && (
          <div hidden={page !== "create"}>
            <CreateCard key={createKey} active={active && page === "create"} preset={preset} handed={handed} onTook={took} suggestions={admin} ask={ask} onDraft={noteDraft} onLeave={() => go("")} onReset={newCard} />
          </div>
        )}
        {seen.sources && (
          <div hidden={page !== "sources"}>
            <SourcesView active={active && page === "sources"} onReview={reviewDraft} />
          </div>
        )}
        {seen.podcasts && (
          <div hidden={page !== "podcasts"}>
            <PodcastsView active={active && page === "podcasts"} onReview={reviewDraft} />
          </div>
        )}
        {seen.youtube && (
          <div hidden={page !== "youtube"}>
            <YoutubeView active={active && page === "youtube"} status={youtube.status} onReview={reviewDraft} />
          </div>
        )}
        {seen.original && (
          <div hidden={page !== "original"}>
            <OriginalCardView ask={ask} active={active && page === "original"} />
          </div>
        )}
        {seen.print && (
          <div hidden={page !== "print"}>
            <PrintView cards={cards} />
          </div>
        )}
        {seen.import && (
          <div hidden={page !== "import"}>
            <ImportView active={active && page === "import"} />
          </div>
        )}
      </section>
    </CardsContext.Provider>
  );
}
