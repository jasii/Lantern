import { useContext, useEffect, useMemo, useState } from "react";
import { Empty } from "../admin/bits";
import { count, duration } from "../admin/format";
import { hourText } from "../admin/OverviewTab";
import type { Digest, KidDigest } from "../admin/types";
import { LoadCache, useLoad } from "../admin/useLoad";
import { NEW_CHILD } from "../app/route";
import { getJson } from "../lib/api";
import { titleOf } from "../lib/cards";
import { Avatar } from "../components/Avatar";
import { limitText } from "../lib/households";
import type { Card } from "../lib/types";
import type { ChildRules, Member } from "./types";

interface Props {
  children: Member[];
  cards: Card[];
  isOwner: boolean;
  /** Opens the page of a child by id, or NEW_CHILD to add one. */
  onEdit: (id: string) => void;
  onError: (message: string) => void;
}

/** One line of rule chips from the saved rules. */
function ruleChips(rules: ChildRules | undefined, member: Member, cards: Card[]): string[] {
  const chips: string[] = [];
  chips.push(rules ? (rules.pin ? "PIN on" : "No PIN") : member.has_pin ? "PIN on" : "No PIN");
  const limit = rules ? rules.dailyLimitMinutes : member.daily_limit_minutes;
  chips.push(limitText(limit));
  const start = rules ? rules.quietStart : member.quiet_start;
  const end = rules ? rules.quietEnd : member.quiet_end;
  if (start && end) chips.push(`Quiet ${start} to ${end}`);
  if (rules?.storyLock) {
    const book = cards.find((c) => c.slug === rules.storyLockSlug);
    chips.push(`Locked to ${book ? titleOf(book) : "one book"}`);
  }
  if (rules?.curated) chips.push("Curated shelf");
  if (rules ? rules.requireApproval : member.require_approval) chips.push("New books need approval");
  if (rules ? rules.ageFilter : member.age_filter) chips.push("Books for their age");
  return chips;
}

function WeeklySummary({ kid }: { kid?: KidDigest }) {
  if (!kid) return null;
  if (kid.empty) return <p className="fam-week">No listening this week yet.</p>;
  return (
    <p className="fam-week">
      <strong>This week:</strong> {duration(kid.listenSec)} across {count(kid.plays, "play")}
      {kid.topCards.length > 0 && <> · Top: {kid.topCards.map((c) => c.title).join(", ")}</>}
      {kid.usualHour !== null && <> · Usually {hourText(kid.usualHour)}</>}
    </p>
  );
}

/** The family's children, one row each: rules, this week's listening and Edit. */
export function ChildrenPanel({ children, cards, isOwner, onEdit, onError }: Props) {
  const cache = useContext(LoadCache);
  const [rules, setRules] = useState(() => (cache?.get("rules") ?? {}) as Record<string, ChildRules>);
  const { data: week } = useLoad<Digest>("/api/admin/digest?scope=household", onError);
  const digest = useMemo<Record<string, KidDigest>>(() => Object.fromEntries(week?.kids.map((k) => [k.id, k]) ?? []), [week]);
  const ids = children.map((c) => c.id).join(",");

  // Each card's chips and summary come from the household's own endpoints, so nothing from another household can show here.
  useEffect(() => {
    let stale = false;
    Promise.all(
      children.map((c) =>
        getJson<ChildRules>(`/api/household/children/${c.id}/rules`).then(
          (r) => [c.id, r] as const,
          (err: Error) => {
            if (!stale) onError(`Couldn't load ${c.username}'s rules: ${err.message}`);
            return null;
          },
        ),
      ),
    ).then((rows) => {
      if (stale) return;
      const next = Object.fromEntries(rows.filter((r): r is readonly [string, ChildRules] => r !== null));
      cache?.set("rules", next);
      setRules(next);
    });
    return () => {
      stale = true;
    };
  }, [ids, onError, cache]);

  return (
    <section className="panel" aria-labelledby="fam-children-h">
      <div className="panel-header">
        <h2 id="fam-children-h">Children</h2>
        {isOwner && <button type="button" id={`edit-child-${NEW_CHILD}`} className="primary-btn" onClick={() => onEdit(NEW_CHILD)}>Add a child</button>}
      </div>
      {children.length === 0 ? (
        <Empty>{isOwner ? "No children yet. Add one to get started." : "No children yet. The owner of this family adds them."}</Empty>
      ) : (
        <ul className="fam-rows">
          {children.map((c) => (
            <li key={c.id}>
              <Avatar who={c} size="sm" />
              <strong>{c.username}</strong>
              <button type="button" id={`edit-child-${c.id}`} className="back-btn" aria-label={`Edit ${c.username}`} onClick={() => onEdit(c.id)}>Edit</button>
              <div className="fam-row-more">
                <ul className="fam-chips" aria-label={`${c.username}'s rules`}>
                  {ruleChips(rules[c.id], c, cards).map((chip) => (
                    <li key={chip}>{chip}</li>
                  ))}
                </ul>
                <WeeklySummary kid={digest[c.id]} />
              </div>
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
