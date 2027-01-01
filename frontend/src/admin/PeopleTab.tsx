import { useEffect, useState, type ReactNode } from "react";
import { BackIcon } from "../components/Icons";
import { familyText } from "../lib/people";
import { Avatar, Empty, FamilyLinks, PersonLink, ServerPager, Table } from "./bits";
import { Charts, ChartTooltip, rangeText, SummaryTiles, type Metric } from "./charts";
import { useAdmin } from "./context";
import { ago, duration, roleName } from "./format";
import { PlaysTable } from "./PlaysTable";
import type { Analytics, History, PersonRow } from "./types";
import { Loading } from "../components/Loading";
import { useLoad } from "./useLoad";

type SortKey = "listenSec" | "plays" | "lastAt" | "username";

function Sparkline({ values }: { values: number[] }) {
  const max = Math.max(...values, 0);
  if (!max || values.length < 2) return <span className="adm-muted">No plays</span>;
  const points = values
    .map((v, i) => `${((i / (values.length - 1)) * 96 + 2).toFixed(1)},${(24 - (v / max) * 20).toFixed(1)}`)
    .join(" ");
  return (
    <svg className="adm-spark" viewBox="0 0 100 26" aria-hidden="true">
      <polyline points={points} />
    </svg>
  );
}

export function PeopleList({ people }: { people?: PersonRow[] }) {
  const { openPerson } = useAdmin();
  const [query, setQuery] = useState("");
  const [sort, setSort] = useState<SortKey>("listenSec");
  const q = query.trim().toLowerCase();
  const rows = people
    ?.filter((p) => p.username.toLowerCase().includes(q) || familyText(p.families).toLowerCase().includes(q))
    .sort((a, b) => (sort === "username" ? a.username.localeCompare(b.username) : (b[sort] || 0) - (a[sort] || 0)));

  return (
    <section className="panel">
      <div className="adm-tools">
        <input type="search" className="adm-input" placeholder="Search people" aria-label="Search people" value={query} onChange={(e) => setQuery(e.target.value)} />
        <select className="select-input" aria-label="Sort people" value={sort} onChange={(e) => setSort(e.target.value as SortKey)}>
          <option value="listenSec">Most time listened</option>
          <option value="plays">Most plays</option>
          <option value="lastAt">Last played</option>
          <option value="username">Name</option>
        </select>
      </div>
      {rows && (rows.length ? (
        <Table head={<><th>Person</th><th className="adm-num">Plays</th><th className="adm-num">Time</th><th className="adm-opt">Trend</th><th>Last played</th></>}>
          {rows.map((p) => (
            <tr key={p.id} className="adm-click" onClick={() => openPerson(p.id)}>
              <td>
                <div className="adm-person">
                  <Avatar name={p.username} avatar={p.avatar} avatarUrl={p.avatarUrl} />
                  <div>
                    <PersonLink id={p.id} name={p.username} />
                    <span className="adm-sub">{roleName(p.role)}{p.isActive ? "" : " · Disabled"}{familyText(p.families) && <> · <FamilyLinks families={p.families} personId={p.id} /></>}</span>
                  </div>
                </div>
              </td>
              <td className="adm-num">{p.plays.toLocaleString()}</td>
              <td className="adm-num">{duration(p.listenSec)}</td>
              <td className="adm-opt"><Sparkline values={p.trend} /></td>
              <td>{ago(p.lastAt)}</td>
            </tr>
          ))}
        </Table>
      ) : (
        <Empty>No one matches that search.</Empty>
      ))}
    </section>
  );
}

interface DetailProps {
  personId: string;
  days: number;
  metric: Metric;
  onBack: () => void;
  onEdit: () => void;
}

interface StatsProps {
  personId: string;
  days: number;
  metric: Metric;
  /** "household" limits what a server admin sees to their active household, as for a parent. */
  scope?: "household";
  /** Shown above the charts, next to the person's name. */
  head?: (user: Analytics["user"]) => ReactNode;
}

/** One person's summary, charts and recent plays. Shared by the admin People tab and the family Listening tab. */
export function PersonStats({ personId, days, metric, scope, head }: StatsProps) {
  const { onError } = useAdmin();
  const [page, setPage] = useState(1);
  useEffect(() => setPage(1), [days, personId]);

  const id = encodeURIComponent(personId);
  const extra = scope ? `&scope=${scope}` : "";
  const { data, loading } = useLoad<Analytics>(`/api/admin/analytics?days=${days}&user_id=${id}${extra}`, onError);
  const { data: history, loading: historyLoading } = useLoad<History>(`/api/admin/history?days=${days}&user_id=${id}&page=${page}&page_size=10${extra}`, onError);

  return (
    <ChartTooltip>
      {head?.(data?.user)}
      {loading && <Loading />}
      {data && (
        <>
          <SummaryTiles data={data} />
          <div className="adm-grid">
            <Charts data={data} metric={metric} days={days} />
          </div>
        </>
      )}
      <section className="panel adm-after-grid">
        <h2 className="adm-title">Recent plays</h2>
        {historyLoading && <Loading />}
        {history && (history.plays.length ? (
          <>
            <PlaysTable plays={history.plays} showPerson={false} />
            <ServerPager page={history.page} pages={history.pages} onChange={setPage} />
          </>
        ) : (
          <Empty>Nothing played {rangeText(days)}.</Empty>
        ))}
      </section>
    </ChartTooltip>
  );
}

export function PersonDetail({ personId, days, metric, onBack, onEdit }: DetailProps) {
  return (
    <PersonStats
      personId={personId}
      days={days}
      metric={metric}
      head={(user) => (
        <div className="adm-person-bar">
          <button type="button" className="back-btn" onClick={onBack}>
            <BackIcon />
            All people
          </button>
          <div className="adm-person-head">
            {user && (
              <>
                <Avatar name={user.username} avatar={user.avatar} avatarUrl={user.avatarUrl} />
                <div>
                  <h2>{user.username}</h2>
                  <p>
                    {roleName(user.role)}{user.is_active ? "" : " · Disabled"}{familyText(user.families) && <> · <FamilyLinks families={user.families} personId={personId} /></>} · Joined{" "}
                    {new Date(user.created_at * 1000).toLocaleDateString(undefined, { month: "long", day: "numeric", year: "numeric" })}
                  </p>
                </div>
              </>
            )}
          </div>
          <button type="button" className="primary-btn" onClick={onEdit}>Edit account</button>
        </div>
      )}
    />
  );
}
