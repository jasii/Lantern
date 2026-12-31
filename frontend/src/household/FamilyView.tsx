import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type KeyboardEvent } from "react";
import { FAMILY_TABS, NEW_CHILD, type FamilyTab } from "../app/route";
import type { Navigate } from "../app/useRouter";
import { AdminContext } from "../admin/context";
import { ApprovalsPanel } from "../admin/ApprovalsPanel";
import { nextTab } from "../admin/tabKeys";
import { LoadCache, useLoad } from "../admin/useLoad";
import { ChipStrip } from "../components/ChipStrip";
import { LoadError } from "../components/LoadError";
import { Loading } from "../components/Loading";
import { isOwner } from "../lib/households";
import type { Card, User } from "../lib/types";
import { AdultsPanel } from "./AdultsPanel";
import { ChildPage } from "./ChildPage";
import { ChildrenPanel } from "./ChildrenPanel";
import { FamilyNamePanel } from "./FamilyNamePanel";
import { ListeningTab } from "./ListeningTab";
import { AccountSettings } from "./SettingsTabs";
import type { HouseholdData } from "./types";

interface Props {
  tab: FamilyTab;
  /** The child being edited, NEW_CHILD while adding one, or "". */
  childId: string;
  navigate: Navigate;
  user: User;
  cards: Card[];
  /** Asks for the library again, after a child is edited. */
  libraryChanged: () => void;
  onUserChanged: () => Promise<void>;
  openCard: (slug: string) => void;
}

const LABELS: Record<FamilyTab, string> = {
  children: "Family",
  approvals: "Approvals",
  listening: "Listening",
  account: "Account",
};

/** The household view for its adults: children and their rules (for the owner also the adults), approvals, listening and their own account. */
export default function FamilyView({ tab, childId, navigate, user, cards, libraryChanged, onUserChanged, openCard }: Props) {
  const [error, onError] = useState("");
  const owner = isOwner(user);
  const data = useLoad<HouseholdData>("/api/household", onError);
  // Lives as long as this view, so switching between its tabs does not start from an empty page.
  const [cache] = useState(() => new Map<string, unknown>());
  const [revision, setRevision] = useState(0);
  // Bumped by "Try again" so every tab that loads its own data starts over.
  const [attempt, setAttempt] = useState(0);

  // Children removed here, left out at once instead of when the family has loaded again.
  const [removed, setRemoved] = useState<ReadonlySet<string>>(new Set());
  const kids = useMemo(() => data.data?.members.filter((m) => m.role === "kid" && !removed.has(m.id)) ?? [], [data.data, removed]);
  const adults = useMemo(() => data.data?.members.filter((m) => m.role !== "kid") ?? [], [data.data]);

  const show = useCallback(
    (next: FamilyTab) => {
      navigate({ familyTab: next, childId: "" });
      scrollTo(0, 0);
    },
    [navigate],
  );

  const actions = useMemo(() => ({ onError, openCard, openPerson: () => {} }), [openCard]);

  const tabKeys = (e: KeyboardEvent) => {
    const next = nextTab(e.key, FAMILY_TABS.indexOf(tab), FAMILY_TABS.length);
    if (next === null) return;
    e.preventDefault();
    show(FAMILY_TABS[next]);
    document.getElementById(`fam-tab-${FAMILY_TABS[next]}`)?.focus();
  };

  const editMe = () => {
    show("account");
    // The Edit button goes away with its tab, so the keyboard carries on from the tab that opens.
    document.getElementById("fam-tab-account")?.focus();
  };

  const reload = useCallback(() => {
    data.reload();
    setRevision((r) => r + 1);
  }, [data.reload]);

  const adding = childId === NEW_CHILD && owner;
  const child = kids.find((k) => k.id === childId) ?? null;
  const editing = tab === "children" && !!data.data && (adding || !!child);
  // Replaces the form's own entry, so Back from the family doesn't open it again.
  const closeChild = () => navigate({ childId: "" }, { replace: true });
  // An address for a child who is not in this family (any more) shows the family.
  const lost = tab === "children" && !!childId && !!data.data && !editing;
  useEffect(() => {
    if (lost) navigate({ childId: "" }, { replace: true });
  }, [lost, navigate]);

  // A child's page and the family each start at the top. Back from a child, the keyboard carries on from the button that opened them.
  const last = useRef(childId);
  useLayoutEffect(() => {
    if (last.current === childId) return;
    scrollTo(0, 0);
    // Only when the focus went away with the page: a pressed tab keeps it.
    if (!childId && tab === "children" && document.activeElement === document.body) {
      const opener = document.getElementById(`edit-child-${last.current}`) ?? document.getElementById(`edit-child-${NEW_CHILD}`);
      opener?.focus({ preventScroll: true });
    }
    last.current = childId;
  }, [childId, tab]);

  return (
    <AdminContext.Provider value={actions}>
    <LoadCache.Provider value={cache}>
      <section>
        <div className="adm-bar-row tab-bar panel">
          <ChipStrip className="adm-tabs" role="tablist" aria-label="Family sections" selected={tab} onKeyDown={tabKeys}>
            {FAMILY_TABS.map((t) => (
              <button
                key={t}
                type="button"
                role="tab"
                id={`fam-tab-${t}`}
                aria-selected={t === tab}
                aria-controls="fam-panel"
                tabIndex={t === tab ? 0 : -1}
                className={`chip-btn${t === tab ? " active" : ""}`}
                onClick={() => show(t)}
              >
                {LABELS[t]}
              </button>
            ))}
          </ChipStrip>
        </div>
        {error && <LoadError message={error} onRetry={() => { onError(""); reload(); setAttempt((n) => n + 1); }} />}
        <div role="tabpanel" id="fam-panel" key={attempt} aria-labelledby={`fam-tab-${tab}`}>
          {tab === "children" && data.loading && <Loading />}
          {editing && (
            <ChildPage
              key={childId}
              child={adding ? null : child}
              cards={cards}
              familyName={data.data!.household.name}
              isOwner={owner}
              onClose={closeChild}
              onRemoved={(id) => setRemoved((was) => new Set(was).add(id))}
              onLeave={() => {
                reload();
                libraryChanged();
              }}
            />
          )}
          {tab === "children" && data.data && !editing && (
            <div className="adm-stack">
              <ChildrenPanel children={kids} cards={cards} isOwner={owner} onEdit={(id) => navigate({ childId: id })} onError={onError} />
              {owner && <AdultsPanel adults={adults} meId={user.id} onEditMe={editMe} reload={reload} onChanged={onUserChanged} onError={onError} />}
              {owner && <FamilyNamePanel user={user} onUserChanged={onUserChanged} />}
            </div>
          )}
          {tab === "approvals" && <ApprovalsPanel active always revision={revision} />}
          {tab === "listening" && <ListeningTab me={user} kids={kids} />}
          {tab === "account" && <AccountSettings user={user} kids={data.data ? kids : null} onSaved={onUserChanged} />}
        </div>
      </section>
    </LoadCache.Provider>
    </AdminContext.Provider>
  );
}
