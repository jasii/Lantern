import { useCallback, useLayoutEffect, useRef, useState, type KeyboardEvent } from "react";
import { ADMIN_TABS, NEW_ACCOUNT, type AdminTab, type Route } from "../app/route";
import type { RefreshSummary } from "../app/useLibrary";
import type { Navigate } from "../app/useRouter";
import type { User } from "../lib/types";
import { ChipStrip } from "../components/ChipStrip";
import { LoadError } from "../components/LoadError";
import { AccountPage } from "./AccountPage";
import { AccountsTab, type FamilyTarget } from "./AccountsTab";
import { ApprovalsPanel } from "./ApprovalsPanel";
import type { Metric } from "./charts";
import { CollectionsTab } from "./CollectionsTab";
import { AdminContext } from "./context";
import { capital } from "./format";
import { HistoryTab } from "./HistoryTab";
import { LibraryTab } from "./LibraryTab";
import { OverviewTab } from "./OverviewTab";
import { PeopleList, PersonDetail } from "./PeopleTab";
import { SharingPage } from "./SharingPage";
import { SystemTab } from "./system/SystemTab";
import { nextTab } from "./tabKeys";
import type { Account, Analytics, Collections, Digest, LibraryStats, Suggestion } from "./types";
import { useLoad } from "./useLoad";

const RANGES: [number, string][] = [[7, "7d"], [30, "30d"], [365, "1y"], [0, "All"]];
const RANGED_TABS: AdminTab[] = ["overview", "people", "history"];

interface Props {
  active: boolean;
  tab: AdminTab;
  personId: string;
  /** The account being edited, NEW_ACCOUNT while adding one, or "". */
  accountId: string;
  /** The family whose cards are being chosen, or "". */
  sharingId: string;
  /** The setting to open in the System tab, or "". */
  section: Route["section"];
  navigate: Navigate;
  user: User;
  onUserChanged: () => Promise<void>;
  refreshLibrary: () => Promise<RefreshSummary>;
  refreshRecap: () => void;
  openCard: (slug: string) => Promise<void>;
}

export default function AdminView({ active, tab, personId, accountId, sharingId, section, navigate, user, onUserChanged, refreshLibrary, refreshRecap, openCard }: Props) {
  const [days, setDays] = useState(30);
  const [metric, setMetric] = useState<Metric>("plays");
  const [error, onError] = useState("");

  // Only the visible tab loads anything.
  const on = (...tabs: AdminTab[]) => active && tabs.includes(tab);
  // A page over the list of accounts: one account, or what one family is given.
  const page = accountId || (sharingId && `sharing/${sharingId}`);
  const listing = on("accounts") && !page;
  const analytics = useLoad<Analytics>(on("overview") || (on("people") && !personId) ? `/api/admin/analytics?days=${days}` : null, onError);
  const digest = useLoad<Digest>(on("overview") ? "/api/admin/digest" : null, onError);
  const accounts = useLoad<{ users: Account[] }>(listing ? "/api/admin/users" : null, onError);
  const stats = useLoad<LibraryStats>(on("library") ? "/api/admin/library/stats" : null, onError);
  const collections = useLoad<Collections>(on("collections") ? "/api/admin/collections" : null, onError);
  // Always loaded while Admin is open, for the badge on the tab.
  const suggestions = useLoad<{ suggestions: Suggestion[] }>(active ? "/api/admin/ai/suggestions?status=pending" : null, onError);
  const pending = suggestions.data?.suggestions.length ?? 0;

  const show = useCallback(
    (nextTab: AdminTab, nextPerson = "") => {
      navigate({ tab: nextTab, personId: nextPerson, accountId: "", sharingId: "", section: "" });
      scrollTo(0, 0);
    },
    [navigate],
  );

  // The family a link asked for; a new object each time, so the same link works twice.
  const [family, setFamily] = useState<FamilyTarget | null>(null);

  const actions = {
    onError,
    openPerson: (id: string) => show("people", id),
    openFamily: (name: string, person: string) => {
      setFamily({ name, personId: person });
      show("accounts");
    },
    openCard: (slug: string) => {
      openCard(slug).catch((err: Error) => onError(err.message));
    },
  };

  // Where the page was opened: the button pressed in the list, or the person whose page it was.
  const opener = useRef<{ button?: HTMLElement; person?: string }>({});
  const openAccount = (id: string, from: { button?: HTMLElement; person?: string }) => {
    opener.current = from;
    navigate({ tab: "accounts", personId: "", accountId: id, sharingId: "" });
  };
  const openSharing = (id: string, button: HTMLElement) => {
    opener.current = { button };
    navigate({ tab: "accounts", personId: "", accountId: "", sharingId: id });
  };
  // Replaces the form's own entry, so Back doesn't open it again.
  const closePage = () => {
    const { person = "" } = opener.current;
    navigate({ tab: person ? "people" : "accounts", personId: person, accountId: "", sharingId: "" }, { replace: true });
  };
  // Such a page and the page it was opened from each start at the top. Back in the list, the keyboard carries on from the button that opened it.
  const lastPage = useRef(page);
  useLayoutEffect(() => {
    if (lastPage.current === page) return;
    lastPage.current = page;
    if (!active) return;
    scrollTo(0, 0);
    if (page) return;
    // Only when the focus went away with the page: a pressed tab keeps it.
    if (document.activeElement === document.body) {
      const { button } = opener.current;
      const back = button?.isConnected && !button.closest("[hidden]") ? button : document.querySelector<HTMLElement>('[id^="adm-tab-"][aria-selected="true"]');
      back?.focus({ preventScroll: true });
    }
    opener.current = {};
  }, [page, active]);

  // After a change to any account, refresh whatever shows it.
  const [revision, setRevision] = useState(0);
  const accountsChanged = () => {
    accounts.reload();
    analytics.reload();
    setRevision((r) => r + 1);
  };

  // "Try again" on the banner: every load asks again and the open tab starts over.
  const [attempt, setAttempt] = useState(0);
  const retry = () => {
    onError("");
    [analytics, digest, accounts, stats, collections, suggestions].forEach((load) => load.reload());
    setAttempt((n) => n + 1);
  };

  const tabKeys = (e: KeyboardEvent) => {
    const next = nextTab(e.key, ADMIN_TABS.indexOf(tab), ADMIN_TABS.length);
    if (next === null) return;
    e.preventDefault();
    show(ADMIN_TABS[next]);
    document.getElementById(`adm-tab-${ADMIN_TABS[next]}`)?.focus();
  };

  const segment = <T extends string | number>(label: string, options: [T, string][], value: T, set: (v: T) => void) => (
    <div className="adm-seg" role="group" aria-label={label}>
      {options.map(([key, text]) => (
        <button key={key} type="button" aria-pressed={key === value} onClick={() => set(key)}>{text}</button>
      ))}
    </div>
  );

  return (
    <AdminContext.Provider value={actions}>
      <section hidden={!active} inert={!active}>
        <div className="adm-bar-row tab-bar panel">
          <ChipStrip className="adm-tabs" role="tablist" aria-label="Admin sections" selected={`${active} ${tab}`} onKeyDown={tabKeys}>
            {ADMIN_TABS.map((t) => (
              <button
                key={t}
                type="button"
                role="tab"
                id={`adm-tab-${t}`}
                aria-selected={t === tab}
                aria-controls="adm-panel"
                tabIndex={t === tab ? 0 : -1}
                className={`chip-btn${t === tab ? " active" : ""}`}
                onClick={() => show(t)}
              >
                {capital(t)}
                {t === "collections" && pending > 0 && <> <span className="adm-badge">{pending}</span></>}
              </button>
            ))}
          </ChipStrip>
          <div className="adm-filters">
            {(tab === "overview" || personId) && segment<Metric>("Charts show", [["plays", "Plays"], ["time", "Time"]], metric, setMetric)}
            {RANGED_TABS.includes(tab) && segment("Date range", RANGES, days, setDays)}
          </div>
        </div>
        {error && <LoadError message={error} onRetry={retry} />}

        <div role="tabpanel" id="adm-panel" key={attempt} aria-labelledby={`adm-tab-${tab}`}>
        {on("overview") && <OverviewTab data={analytics.data} metric={metric} days={days} digest={digest.data} />}
        {/* Hidden, not removed, so searches and sort orders are still there on return. */}
        <div hidden={tab !== "people" || !!personId}>
          <PeopleList people={analytics.data?.people} />
        </div>
        {on("people") && personId && (
          <PersonDetail key={`${personId}-${revision}`} personId={personId} days={days} metric={metric} onBack={() => show("people")} onEdit={() => openAccount(personId, { person: personId })} />
        )}
        <HistoryTab days={days} active={on("history")} />
        {on("accounts") && accountId && (
          <AccountPage
            key={accountId}
            accountId={accountId}
            meId={user.id}
            onClose={closePage}
            onSaved={async () => {
              if (accountId === user.id) await onUserChanged();
              accountsChanged();
            }}
            onDeleted={() => {
              // Their own page is gone too, so this ends in the list.
              opener.current = {};
              accountsChanged();
            }}
            libraryChanged={() => refreshLibrary().catch(() => {})}
          />
        )}
        {on("accounts") && sharingId && <SharingPage key={sharingId} familyId={sharingId} onClose={closePage} onSaved={accountsChanged} />}
        {/* Hidden, not removed, while such a page is open, so the opened families are still open on return. */}
        <div hidden={tab !== "accounts" || !!page}>
          <ApprovalsPanel active={listing} revision={revision} />
          <AccountsTab
            active={listing}
            accounts={accounts.data?.users}
            revision={revision}
            me={user}
            target={family}
            onAdd={(button) => openAccount(NEW_ACCOUNT, { button })}
            onEdit={(account, button) => openAccount(account.id, { button })}
            onSharing={openSharing}
            onChanged={accountsChanged}
            onError={onError}
          />
        </div>
        {on("library") && (
          <LibraryTab
            data={stats.data}
            onEdited={() => {
              stats.reload();
              refreshLibrary().catch((err: Error) => onError(err.message));
            }}
          />
        )}
        <div hidden={tab !== "collections"}>
          <CollectionsTab
            data={collections.data}
            suggestions={suggestions.data?.suggestions}
            reload={() => {
              collections.reload();
              suggestions.reload();
            }}
          />
        </div>
        {on("system") && <SystemTab section={section} refreshLibrary={refreshLibrary} refreshRecap={refreshRecap} />}
        </div>
      </section>
    </AdminContext.Provider>
  );
}
