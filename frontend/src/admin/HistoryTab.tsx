import { useEffect, useState } from "react";
import { Empty, ServerPager } from "./bits";
import { rangeText } from "./charts";
import { useAdmin } from "./context";
import { count } from "./format";
import { PlaysTable } from "./PlaysTable";
import type { History } from "./types";
import { useLoad } from "./useLoad";

export function HistoryTab({ days, active }: { days: number; active: boolean }) {
  const { onError } = useAdmin();
  const [text, setText] = useState("");
  const [query, setQuery] = useState("");
  const [page, setPage] = useState(1);

  // Search once the typing pauses.
  useEffect(() => {
    const timer = setTimeout(() => setQuery(text), 250);
    return () => clearTimeout(timer);
  }, [text]);
  useEffect(() => setPage(1), [days, query]);

  const { data } = useLoad<History>(
    active ? `/api/admin/history?days=${days}&q=${encodeURIComponent(query)}&page=${page}` : null,
    onError,
  );

  return (
    <section className="panel" hidden={!active} inert={!active}>
      <div className="adm-tools">
        <input type="search" className="adm-input" placeholder="Search card, person, app or IP" aria-label="Search history" value={text} onChange={(e) => setText(e.target.value)} />
        <span className="summary-hint" aria-live="polite">{data && count(data.total, "play")}</span>
      </div>
      {data && (data.plays.length ? (
        <>
          <PlaysTable plays={data.plays} />
          <ServerPager page={data.page} pages={data.pages} onChange={setPage} />
        </>
      ) : (
        <Empty>{query ? "No plays match that search." : `Nothing played ${rangeText(days)}.`}</Empty>
      ))}
    </section>
  );
}
