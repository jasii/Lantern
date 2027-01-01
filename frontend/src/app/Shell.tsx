import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { AiProvider } from "../components/Ai";
import { Loading } from "../components/Loading";
import { MiniPlayer } from "../components/MiniPlayer";
import { PinModal } from "../components/PinModal";
import { RestScreen } from "../components/RestScreen";
import { TopBar } from "../components/TopBar";
import { BackIcon } from "../components/Icons";
import { MoreBooks } from "../library/MoreBooks";
import { StoryView } from "../library/StoryView";
import { DuplicateContext } from "../library/duplicate";
import { LibraryView } from "../library/LibraryView";
import { LayoutContext } from "../player/layoutContext";
import { resolveLayout } from "../lib/playerLayout";
import { PlayerProvider, usePlayer } from "../player/PlayerContext";
import { PlayerView } from "../player/PlayerView";
import { OfflineProvider, useOfflineState } from "../offline/OfflineContext";
import { scopeOf } from "../offline/scope";
import { offlineLibrary } from "../offline/convert";
import type { OfflineTracker } from "../offline/tracker";
import { useRecap } from "../recap/useRecap";
import { api, jsonBody } from "../lib/api";
import { inNoFamily, resumePoint } from "../lib/cards";
import { childView, storyCard } from "../lib/childView";
import { addCardsMode, cardsPageFor } from "../lib/addCards";
import type { DraftPrefill } from "../lib/cardJobs";
import { navAccess } from "../lib/households";
import { useWaitingCards } from "../cards/useWaitingCards";
import { loadProfiles } from "../lib/profiles";
import type { Rest } from "../lib/rest";
import type { User } from "../lib/types";
import type { View } from "./route";
import { useLibrary } from "./useLibrary";
import { useRouter } from "./useRouter";
import { safeFetch } from "../offline/reachability";

// Only adults open Admin and Family and Recap is seasonal, so neither is in the first download.
const AdminView = lazy(() => import("../admin/AdminView"));
const CardsView = lazy(() => import("../cards/CardsView"));
const FamilyView = lazy(() => import("../household/FamilyView"));
const SettingsView = lazy(() => import("../settings/SettingsView"));
const RecapViewer = lazy(() => import("../recap/RecapViewer"));

interface Props {
  user: User;
  onUserChanged: () => Promise<void>;
  onSignedOut: () => void;
}

export function Shell(props: Props) {
  return <OfflineProvider user={props.user}>{(tracker) => <ShellBody {...props} tracker={tracker} />}</OfflineProvider>;
}

const NO_AGE_SHELVES: ReturnType<typeof useLibrary>["ageShelves"] = [];

/** The library as the person sees it: the server's list online, only the saved books (within their rules) offline. */
function useVisibleLibrary(user: Props["user"], online: ReturnType<typeof useLibrary>) {
  const { offline, saved, manifest, tracker } = useOfflineState();
  const adult = user.role !== "kid";
  const cards = useMemo(
    () => (offline ? offlineLibrary(online.cards, saved.map((s) => s.card), manifest?.rules ?? null, adult, tracker.localProgress()) : online.cards),
    [offline, online.cards, saved, manifest, adult, tracker],
  );
  // Back online: the list may have changed while away.
  const wasOffline = useRef(offline);
  useEffect(() => {
    if (wasOffline.current && !offline) online.refresh().catch(() => {});
    wasOffline.current = offline;
  }, [offline, online.refresh]);
  return useMemo(
    () => (offline ? { ...online, cards, loaded: !online.restoring, loadError: "", ageShelves: NO_AGE_SHELVES, find: (slug: string) => cards.find((c) => c.slug === slug) } : online),
    [offline, online, cards],
  );
}

function ShellBody(props: Props & { tracker: OfflineTracker }) {
  const online = useLibrary(scopeOf(props.user));
  const library = useVisibleLibrary(props.user, online);
  // Only a child with a story lock or a curated shelf can be refused a book.
  const limited = props.user.role === "kid" && !!(props.user.childRules?.storyLock || props.user.childRules?.curated);
  // Closed by parent controls: from /api/auth/me on load, or a "rest" reply while playing.
  const [rest, setRest] = useState<Rest | null>(props.user.rest ?? null);
  useEffect(() => setRest(props.user.rest ?? null), [props.user]);
  const layout = useMemo(() => resolveLayout(props.user.playerLayout), [props.user.playerLayout]);
  return (
    <LayoutContext.Provider value={layout}>
    <PlayerProvider probeRefusals={limited} maxVolume={props.user.maxVolume ?? 100} onCardFinished={library.markFinished} onRest={setRest} offline={props.tracker}>
      {rest && props.user.role === "kid" ? (
        <RestScreen
          rest={rest}
          onOpen={() => {
            setRest(null);
            props.onUserChanged().catch(() => {}); // asks again; a still-closed answer brings the screen back
          }}
          onSignOut={() => {
            safeFetch("/api/auth/logout", { method: "POST", credentials: "same-origin" }).finally(props.onSignedOut);
          }}
        />
      ) : (
        <Screens {...props} library={library} />
      )}
    </PlayerProvider>
    </LayoutContext.Provider>
  );
}

function Screens({ user, onUserChanged, onSignedOut, library }: Props & { library: ReturnType<typeof useLibrary> }) {
  const { offline, listenNotice, dismissListenNotice } = useOfflineState();
  const [route, navigate] = useRouter();
  const player = usePlayer();
  const recap = useRecap(route.recap, navigate);
  // The server remembers the lock, so reloading the page doesn't lift it.
  const [kidLocked, setKidLocked] = useState(!!user.locked);
  const [unlocking, setUnlocking] = useState(false);
  // True when this browser is a home device that shows the profile picker.
  const [home, setHome] = useState(false);
  useEffect(() => {
    loadProfiles().then((profiles) => setHome(profiles !== null));
  }, []);

  const kidView = childView(user);
  const story = kidView.kind === "story";
  const curated = kidView.kind === "shelf";
  // "More books": the parent-PIN step, then the whole library until closed or quiet for five minutes.
  const [askMore, setAskMore] = useState(false);
  const [moreOpen, setMoreOpen] = useState(false);

  const parent = user.role !== "kid" && !kidLocked;
  const activeCard = library.cards.find((c) => c.slug === route.slug);
  // A view the person may not see (or a card that is gone) falls back to the library.
  const access = navAccess(user, parent);
  const view: View =
    route.view === "settings"
      ? kidLocked ? "library" : "settings"
      : story
      ? "library"
      : (route.view === "cards" && !access.cards) || (route.view === "admin" && !access.admin) || (route.view === "family" && !access.family)
      ? "library"
      // While the saved copy is being read, the card may still turn up.
      : route.view === "card" && !activeCard && !library.restoring
        ? "library"
        : route.view;

  const cardsPage = cardsPageFor(route.cardsPage, access.admin);
  // An address for a Cards page a parent doesn't have shows the Cards start screen.
  useEffect(() => {
    if (view === "cards" && cardsPage !== route.cardsPage) navigate({ cardsPage }, { replace: true });
  }, [view, cardsPage, route.cardsPage, navigate]);
  const waiting = useWaitingCards(access.admin && !offline, `${view}/${route.cardsPage}`);
  const waitingCount = access.admin ? (waiting.list?.length ?? 0) : 0;

  useEffect(() => {
    // Wait for the server before giving up on a card the cached list does not have.
    const missingCard = route.view === "card" && !library.loaded;
    if (view !== route.view && !missingCard) navigate({ view }, { replace: true });
  }, [view, route.view, library.loaded, navigate]);

  useEffect(() => {
    document.body.classList.toggle("kid-locked", !parent);
    return () => document.body.classList.remove("kid-locked");
  }, [parent]);

  // Opening a card only gets it ready; playback starts from the player.
  useEffect(() => {
    if (view !== "card" || !activeCard || player.card?.slug === activeCard.slug) return;
    const { index, position } = resumePoint(activeCard);
    player.load(activeCard, index, { position });
  }, [view, activeCard?.slug]);

  // Rules a parent changed (seen when the tab regains focus) change which books the child may see.
  const rulesKey = JSON.stringify(user.childRules ?? null);
  const firstRules = useRef(true);
  useEffect(() => {
    if (firstRules.current) {
      firstRules.current = false;
      return;
    }
    library.refresh().catch(() => {});
  }, [rulesKey]);
  useEffect(() => {
    if (!curated) setMoreOpen(false);
  }, [curated]);

  // The server refused a book (story lock, curated shelf): the player shows the friendly text; here we catch up.
  useEffect(() => {
    if (!player.refusal) return;
    onUserChanged().catch(() => {});
    library.refresh().catch(() => {});
  }, [player.refusal]);

  // Ends the parent's unlock on this screen and on the server (end-unlock, not /api/auth/lock, which
  // would also set the parent lock flag on a child's session). If that call fails, the server's own
  // 15 minutes run out by themselves.
  const closeMore = useCallback(() => {
    setMoreOpen(false);
    // Back to the button that opened it, once the dialog has let go of the page.
    setTimeout(() => document.getElementById("more-books-trigger")?.focus(), 0);
    api("/api/auth/end-unlock", jsonBody("POST", {}))
      .catch(() => {})
      .finally(() => library.refresh().catch(() => {}));
  }, [library.refresh]);

  // Admin stays mounted after the first visit so its tab, filters and searches are kept.
  const [adminVisited, setAdminVisited] = useState(false);
  if (view === "admin" && !adminVisited) setAdminVisited(true);
  if (!access.admin && adminVisited) setAdminVisited(false);

  // Cards, too, stays mounted after the first visit: a card half made is still there on return.
  const [cardsVisited, setCardsVisited] = useState(false);
  if (view === "cards" && !cardsVisited) setCardsVisited(true);
  if (!access.cards && cardsVisited) setCardsVisited(false);

  // A book opening moves focus to the player's heading; closing it hands focus back to that book's card,
  // without scrolling down to it: the library opens at the top.
  const prevView = useRef(view);
  const lastSlug = useRef("");
  if (activeCard) lastSlug.current = activeCard.slug;
  useEffect(() => {
    const before = prevView.current;
    prevView.current = view;
    if (view === before) return;
    if (view === "card") {
      requestAnimationFrame(() => document.querySelector<HTMLElement>("h1.view-title")?.focus());
    } else if (before === "card" && view === "library" && lastSlug.current) {
      const slug = lastSlug.current;
      requestAnimationFrame(() => {
        const tile = [...document.querySelectorAll<HTMLElement>("[data-slug]")].find((el) => el.dataset.slug === slug);
        tile?.querySelector<HTMLElement>("button")?.focus({ preventScroll: true });
      });
    }
  }, [view]);

  // A copy of a card, on its way to the card maker.
  const [review, setReview] = useState<{ draftId: string; prefill: DraftPrefill } | null>(null);
  const openCopy = (draftId: string, prefill: DraftPrefill) => {
    setReview({ draftId, prefill });
    navigate({ view: "cards", cardsPage: "create" });
  };
  const reviewTaken = useCallback(() => setReview(null), []);

  const openCard = (slug: string) => {
    navigate({ view: "card", slug });
    window.scrollTo(0, 0);
  };

  // A card made after this page loaded is not in the list yet: ask for it before opening.
  const openMadeCard = async (slug: string) => {
    if (!library.find(slug)) await library.refresh();
    if (!library.find(slug)) throw new Error("That card is no longer in the library.");
    openCard(slug);
  };

  const lock = () => {
    setKidLocked(true);
    api("/api/auth/lock", { method: "POST" }).catch(() => {});
  };

  const askUnlock = useCallback(() => setUnlocking(true), []);

  const signOut = async () => {
    await safeFetch("/api/auth/logout", { method: "POST", credentials: "same-origin" });
    onSignedOut();
  };

  // Now Playing opens whatever the player holds, even from a page that has no card open.
  const nowPlayingSlug = activeCard?.slug ?? (player.card && library.find(player.card.slug) ? player.card.slug : "");
  // The bar follows the listener to every page but the player itself.
  const showMini = view !== "card" && !story && !!player.card;
  const stopPlaying = () => {
    // The bar is about to go, so focus moves to the page's heading first.
    document.querySelector<HTMLElement>("h1.view-title")?.focus({ preventScroll: true });
    // The refreshed list knows where this book stopped, so opening it again resumes there.
    player.stop().then(() => library.refresh()).catch(() => {});
  };
  // Forgets the book too, so nothing says "Now Playing" any more.
  const closePlayer = () => {
    navigate({ view: "library", slug: "" });
    stopPlaying();
  };
  // Pages that list books say so when only the saved ones are shown; the others only say changes can't be saved.
  const showsBooks = view === "library" || view === "card";
  const lockedStory = story ? storyCard(library.cards, kidView.slug) : null;

  const title = {
    library: story ? (lockedStory?.card?.Title || "Your story") : parent ? "Card Library" : "Pick a story",
    card: activeCard?.card?.Title || "Card Player",
    cards: "Cards",
    admin: "Admin",
    family: user.household?.name || "Family",
    settings: "Settings",
  }[view];

  // The top bar already says which of these pages is open, so their heading is only for screen readers.
  // Phones have no links there and keep it, next to the back arrow. A child's shelf always shows its own.
  const quietHead = view === "library" ? (parent && !story ? " is-quiet" : "")
    : view === "family" || view === "cards" || view === "admin" ? " is-quiet-wide" : "";

  // Phones have no links in the top bar, so each page carries its own way back.
  const back = (
    <button
      type="button"
      className="page-back"
      aria-label="Back to the library"
      onClick={() => navigate({ view: "library" })}
    >
      <BackIcon />
    </button>
  );

  return (
    <AiProvider admin={access.admin}>
      <div className={`page-shell${showMini ? " has-mini" : ""}`}>
        <TopBar
          view={view}
          navigate={navigate}
          nowPlayingSlug={nowPlayingSlug}
          access={access}
          waiting={waitingCount}
          user={user}
          kidLocked={kidLocked}
          onToggleLock={() => (kidLocked ? setUnlocking(true) : lock())}
          onParentUnlock={kidLocked ? askUnlock : undefined}
          onSwitch={home ? signOut : undefined}
          recap={recap}
          hideNav={story}
        />
        <main className="page-main">
        <div className={`view-head${quietHead}`}>
          {view !== "library" && view !== "card" && back}
          <h1 className="view-title" tabIndex={-1}>{title}</h1>
        </div>
        {listenNotice && (
          <p className="offline-banner" role="alert">
            This browser can't save your listening while offline, so it may not be counted.{" "}
            <button type="button" className="back-btn" onClick={dismissListenNotice}>OK</button>
          </p>
        )}
        {offline && (
          <p className="offline-banner" role="status">
            {showsBooks ? "You're offline. Showing the books saved on this device." : "You're offline. Changes can't be saved right now."}
          </p>
        )}

        {view === "settings" && (
          <Suspense fallback={null}>
            <SettingsView user={user} home={home} setHome={setHome} recap={recap} onSignOut={signOut} />
          </Suspense>
        )}

        {story ? (
          view === "library" && <StoryView card={lockedStory} loaded={library.loaded} />
        ) : (
          <DuplicateContext.Provider value={access.cards ? openCopy : null}>
            <LibraryView
              hidden={view !== "library"}
              shelf={!parent}
              curated={curated}
              userId={user.id}
              onMore={() => setAskMore(true)}
              library={library}
              filters={route.filters}
              navigate={navigate}
              onOpen={openCard}
              serverAdmin={access.admin}
              noFamily={library.loaded && inNoFamily(user)}
              shelfAdult={parent && (user.household?.role === "owner" || user.household?.role === "parent")}
            />
          </DuplicateContext.Provider>
        )}
        {activeCard && !story && (
          <PlayerView key={activeCard.slug} hidden={view !== "card"} card={activeCard} onBack={() => navigate({ view: "library" })} onClose={closePlayer} />
        )}
        {view === "family" && (
          <Suspense fallback={<Loading />}>
            <FamilyView
              tab={route.familyTab}
              childId={route.childId}
              navigate={navigate}
              user={user}
              cards={library.cards}
              libraryChanged={() => library.refresh().catch(() => {})}
              onUserChanged={onUserChanged}
              openCard={openCard}
            />
          </Suspense>
        )}
        {cardsVisited && !library.restoring && (
          <Suspense fallback={null}>
            <CardsView
              active={view === "cards"}
              page={cardsPage}
              admin={access.admin}
              mode={addCardsMode(user)}
              waiting={waiting}
              cards={library.cards}
              navigate={navigate}
              openCard={openMadeCard}
              libraryChanged={() => library.refresh().catch(() => {})}
              review={review}
              onReviewTaken={reviewTaken}
            />
          </Suspense>
        )}
        {adminVisited && (
          <Suspense fallback={null}>
            <AdminView
              active={view === "admin"}
              tab={route.tab}
              personId={route.personId}
              accountId={route.accountId}
              sharingId={route.sharingId}
              section={route.section}
              navigate={navigate}
              user={user}
              onUserChanged={onUserChanged}
              refreshLibrary={library.refresh}
              refreshRecap={recap.refresh}
              openCard={openMadeCard}
            />
          </Suspense>
        )}
        </main>
      </div>

      {askMore && (
        <PinModal
          canUseBiometrics={false}
          title="More books"
          hint="Ask a grown-up to enter their PIN."
          onClose={() => setAskMore(false)}
          verify={async (pin) => {
            const res = await api("/api/auth/parent-unlock", jsonBody("POST", { pin }));
            if (res.ok) return null;
            return res.status === 429 ? "Too many tries. Wait a moment." : "Incorrect Parent PIN";
          }}
          onUnlocked={() => {
            setAskMore(false);
            setMoreOpen(true);
          }}
        />
      )}
      {moreOpen && curated && <MoreBooks onClose={closeMore} />}
      {unlocking && (
        <PinModal
          canUseBiometrics={!!(window.PublicKeyCredential && user.hasBiometrics)}
          onClose={() => setUnlocking(false)}
          onUnlocked={() => {
            setUnlocking(false);
            setKidLocked(false);
          }}
        />
      )}
      {showMini && <MiniPlayer onOpen={openCard} onStop={stopPlaying} />}
      {recap.slides && (
        <Suspense fallback={null}>
          <RecapViewer slides={recap.slides} onClose={recap.close} />
        </Suspense>
      )}
      {recap.toast && (
        <div className="recap-toast" role="status" aria-live="polite">
          {recap.toast}
        </div>
      )}
    </AiProvider>
  );
}
