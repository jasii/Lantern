import { useState } from "react";
import { Avatar, CardLink, Empty, FamilyLinks, PersonLink } from "../bits";
import { useAdmin } from "../context";
import { ago, when } from "../format";
import { familyText } from "../../lib/people";
import type { Families, Picture } from "../types";
import { useLoad } from "../useLoad";
import { activitySource, eventLabel } from "./activityText";

const FILTERS: [string, string][] = [
  ["", "All activity"],
  ["stream_start", "Plays"],
  ["download_7z", "Card downloads"],
  ["upload_7z", "Card uploads"],
  ["login_success", "Sign-ins"],
  ["login_failed", "Failed sign-ins"],
];

interface Log extends Picture, Families {
  id: number;
  timestamp: number;
  event_type: string;
  client_name?: string | null;
  user_id: string;
  username?: string | null;
  user_exists?: boolean;
  card_slug: string;
  card_title?: string | null;
  card_exists?: boolean;
  ip_address?: string | null;
}

function Row({ log: l }: { log: Log }) {
  const name = l.username || "Server";
  const source = activitySource(l);
  return (
    <li>
      <Avatar name={name} avatar={l.avatar} avatarUrl={l.avatarUrl} />
      <div className="activity-text">
        <strong>{l.user_exists ? <PersonLink id={l.user_id} name={name} /> : name}</strong>
        <span className={l.event_type === "login_failed" ? "activity-failed" : undefined}>
          {eventLabel(l.event_type)}
          {(l.card_exists || l.card_title) && ": "}
          {l.card_exists ? <CardLink slug={l.card_slug} title={l.card_title || l.card_slug} /> : l.card_title}
        </span>
        {familyText(l.families) && <span className="adm-sub"><FamilyLinks families={l.families} personId={l.user_id} /></span>}
        {source && <span className="adm-sub">{source}</span>}
      </div>
      <time className="adm-sub" dateTime={new Date(l.timestamp * 1000).toISOString()} title={when(l.timestamp)}>{ago(l.timestamp)}</time>
    </li>
  );
}

export function ActivityLog() {
  const { onError } = useAdmin();
  const [type, setType] = useState("");
  const { data } = useLoad<{ logs: Log[] }>(`/api/admin/logs${type ? `?event_type=${encodeURIComponent(type)}` : ""}`, onError);

  return (
    <section className="panel set-activity">
      <div className="panel-header">
        <h2>Recent activity</h2>
        <select className="select-input" aria-label="Filter activity" value={type} onChange={(e) => setType(e.target.value)}>
          {FILTERS.map(([value, label]) => (
            <option key={value} value={value}>{label}</option>
          ))}
        </select>
      </div>
      {data && (data.logs.length ? (
        <ul className="activity-list" tabIndex={0} aria-label="Recent activity">
          {data.logs.map((l) => <Row key={l.id} log={l} />)}
        </ul>
      ) : (
        <Empty>{type ? "Nothing of this kind yet." : "No activity yet."}</Empty>
      ))}
    </section>
  );
}
