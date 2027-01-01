import { useEffect, useState } from "react";
import { formatTime } from "../lib/format";
import { Avatar, Empty, FamilyLinks } from "./bits";
import { Charts, ChartTooltip, rangeText, SummaryTiles, type Metric } from "./charts";
import { familyText } from "../lib/people";
import { count, duration } from "./format";
import type { Analytics, Digest, KidDigest, Picture, Stream } from "./types";

/** Who is listening right now, pushed by the server. */
function useLiveStreams() {
  const [streams, setStreams] = useState<Stream[]>([]);
  useEffect(() => {
    const events = new EventSource("/api/admin/streams/live", { withCredentials: true });
    events.onmessage = (e) => {
      try {
        setStreams(JSON.parse(e.data).streams || []);
      } catch {
        // ignore a malformed event; the next one replaces it
      }
    };
    return () => events.close();
  }, []);
  return streams;
}

function LiveStreams({ streams, pictures }: { streams: Stream[]; pictures: Record<string, Picture> }) {
  return (
    <section className="panel adm-live-panel">
      <div className="panel-header">
        <h2>Listening now</h2>
        <span className="summary-hint">{count(streams.length, "stream")}</span>
      </div>
      {streams.map((s, i) => (
        <div className="adm-live" key={i}>
          <Avatar name={s.username} avatar={pictures[s.user_id ?? ""]?.avatar} avatarUrl={pictures[s.user_id ?? ""]?.avatarUrl} />
          <div>
            <strong>{s.username} · {s.card_title}</strong>
            <span>
              {s.state === "playing" ? "Playing" : "Paused"} track {s.track_num}: {s.track_title} · {(s.client_name || "").split("/")[0]} · {s.device_id || s.ip_address}
            </span>
            {familyText(s.families) && <span className="adm-sub"><FamilyLinks families={s.families} personId={s.user_id ?? ""} /></span>}
            <div className="adm-bar">
              <i style={{ width: `${s.duration_sec > 0 ? Math.min(100, (s.position_sec / s.duration_sec) * 100) : 0}%` }} />
            </div>
          </div>
          <span className="adm-live-time">{formatTime(s.position_sec)} / {formatTime(s.duration_sec)}</span>
        </div>
      ))}
    </section>
  );
}

export function hourText(h: number) {
  const next = (h + 1) % 24;
  const label = (n: number) => `${n % 12 === 0 ? 12 : n % 12} ${n < 12 ? "am" : "pm"}`;
  return `${label(h)} to ${label(next)}`;
}

function KidDigestRow({ kid }: { kid: KidDigest }) {
  return (
    <div className="adm-digest-kid">
      <div className="adm-digest-head">
        <Avatar name={kid.username} avatar={kid.avatar} avatarUrl={kid.avatarUrl} />
        <div>
          <strong>{kid.username}</strong>
          {familyText(kid.families) && <span className="adm-sub"><FamilyLinks families={kid.families} personId={kid.id} /></span>}
        </div>
      </div>
      {kid.empty ? (
        <Empty>No listening this week yet. Plays will show up here once {kid.username} presses play.</Empty>
      ) : (
        <ul className="adm-digest-facts">
          <li>
            <span>Listened</span> {duration(kid.listenSec)} across {count(kid.plays, "play")}
          </li>
          <li>
            <span>Top cards</span> {kid.topCards.map((c) => c.title).join(", ")}
          </li>
          <li>
            <span>New favorites</span>{" "}
            {kid.newFavourites.length ? kid.newFavourites.map((c) => `${c.title} (${c.plays}x)`).join(", ") : "None this week"}
          </li>
          {kid.usualHour !== null && (
            <li>
              <span>Usual time</span> {hourText(kid.usualHour)}
            </li>
          )}
        </ul>
      )}
    </div>
  );
}

function WeeklyDigest({ digest }: { digest: Digest }) {
  if (!digest.kids.length) return null;
  return (
    <section className="panel adm-after-grid">
      <div className="panel-header">
        <h2>This week, per kid</h2>
        <span className="summary-hint">Last 7 days</span>
      </div>
      {digest.kids.map((k) => (
        <KidDigestRow key={k.id} kid={k} />
      ))}
    </section>
  );
}

export function OverviewTab({ data, metric, days, digest }: { data?: Analytics; metric: Metric; days: number; digest?: Digest }) {
  const streams = useLiveStreams();
  const pictures = Object.fromEntries([...(digest?.kids ?? []), ...(data?.people ?? [])].map((p) => [p.id, p]));
  // One empty state when there is nothing to show at all, instead of one per panel.
  const quiet = !!data && data.summary.plays === 0 && streams.length === 0;
  return (
    <ChartTooltip>
      {streams.length > 0 && <LiveStreams streams={streams} pictures={pictures} />}
      {digest && <WeeklyDigest digest={digest} />}
      {quiet && (
        <section className="panel adm-after-grid">
          <Empty>Nothing played {rangeText(days)}, and nobody is listening right now.</Empty>
        </section>
      )}
      {data && !quiet && (
        <>
          <SummaryTiles data={data} />
          <div className="adm-grid">
            <Charts data={data} metric={metric} days={days} />
          </div>
        </>
      )}
    </ChartTooltip>
  );
}
