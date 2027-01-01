import { useEffect, useLayoutEffect, useRef, useState, type PointerEvent, type ReactNode } from "react";
import { Cover, CardLink, Empty, Meters, Panel, Tiles } from "./bits";
import { useAdmin } from "./context";
import { capital, count, duration, hourName, localDay, shortDay } from "./format";
import type { Analytics, Group, Point, Status } from "./types";

export type Metric = "plays" | "time";

const WEEKDAYS = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"];
export const STATUS: Record<Status, { label: string; hint: string }> = {
  finished: { label: "Finished", hint: "85% or more" },
  partial: { label: "Partly played", hint: "20 to 84%" },
  sampled: { label: "Barely started", hint: "Under 20%" },
};

export const rangeText = (days: number) => (days ? `in the last ${days === 365 ? "year" : `${days} days`}` : "yet");

const metricText = (p: Point, metric: Metric) => (metric === "plays" ? count(p.plays, "play") : duration(p.listenSec));
const metricValue = (p: Point, metric: Metric) => (metric === "plays" ? p.plays : p.listenSec / 60);

function niceMax(v: number) {
  if (v <= 4) return 4;
  const mag = 10 ** Math.floor(Math.log10(v));
  return [1, 1.4, 1.6, 2, 3, 4, 6, 8, 10].map((m) => m * mag).find((m) => m >= v)!;
}

/** A blank label keeps the axis uncluttered. */
type ChartPoint = Point & { label: string; tip: string };

function Columns({ points, name, metric, days }: { points: ChartPoint[]; name: string; metric: Metric; days: number }) {
  let values = points.map((p) => metricValue(p, metric));
  let unit = metric === "plays" ? "" : "m";
  if (unit && Math.max(...values) > 120) {
    values = values.map((v) => v / 60);
    unit = "h";
  }
  const peak = Math.max(...values, 0);
  if (!peak) return <Empty>Nothing played {rangeText(days)}.</Empty>;
  const max = niceMax(peak);
  const best = points[values.indexOf(peak)];

  return (
    <div className="adm-chart" role="img" aria-label={`${name}. Highest: ${best.tip}, ${metricText(best, metric)}.`}>
      <div className="adm-ticks" aria-hidden="true">
        {[max, max / 2, 0].map((t) => (
          <span key={t}>{t}{t ? unit : ""}</span>
        ))}
      </div>
      <div className="adm-plot">
        {points.map((p, i) => (
          <div key={i} className="adm-col" data-tip={p.tip} data-val={metricText(p, metric)}>
            <i style={{ height: `${((values[i] / max) * 100).toFixed(2)}%` }} />
          </div>
        ))}
      </div>
      <div className="adm-axis" aria-hidden="true">
        {points.map((p, i) => (
          <span key={i}>{p.label && <b>{p.label}</b>}</span>
        ))}
      </div>
    </div>
  );
}

/** One floating tooltip shared by every column chart inside it. */
export function ChartTooltip({ children }: { children: ReactNode }) {
  const [column, setColumn] = useState<HTMLElement | null>(null);
  const tip = useRef<HTMLDivElement>(null);

  useLayoutEffect(() => {
    const el = tip.current;
    if (!el || !column) return;
    const box = column.getBoundingClientRect();
    const half = el.offsetWidth / 2;
    const x = Math.min(innerWidth - half - 8, Math.max(half + 8, box.left + box.width / 2));
    el.style.transform = `translate(${x - half}px, ${box.top - el.offsetHeight - 6}px)`;
  }, [column]);

  useEffect(() => {
    const hide = () => setColumn(null);
    addEventListener("scroll", hide, { passive: true });
    return () => removeEventListener("scroll", hide);
  }, []);

  return (
    <div
      onPointerMove={(e: PointerEvent) => setColumn((e.target as HTMLElement).closest<HTMLElement>(".adm-col"))}
      onPointerLeave={() => setColumn(null)}
    >
      {children}
      {column && (
        <div ref={tip} className="adm-tip" role="presentation">
          <b>{column.dataset.val}</b>
          <span>{column.dataset.tip}</span>
        </div>
      )}
    </div>
  );
}

export function SummaryTiles({ data: d }: { data: Analytics }) {
  const s = d.summary;
  const prior = d.prior?.plays ? d.prior : null; // nothing to compare against before the first play
  const diff = (now: number, before: number | undefined, fmt: (n: number) => string) => {
    if (!prior) return "";
    const delta = now - before!;
    if (!delta) return "Same as the period before";
    return `${delta > 0 ? "Up" : "Down"} ${fmt(Math.abs(delta))} on the period before`;
  };
  const plain = (n: number) => n.toLocaleString();

  return (
    <Tiles
      items={[
        ["Plays", plain(s.plays), diff(s.plays, prior?.plays, plain)],
        ["Time listened", duration(s.listenSec), diff(s.listenSec, prior?.listenSec, duration)],
        ["Different cards", plain(s.cards), diff(s.cards, prior?.cards, plain)],
        d.user
          ? ["Days active", plain(s.daysActive), `Out of ${d.rangeDays}`]
          : ["People listening", plain(s.people), `Out of ${count(d.totalPeople, "account")}`],
        ["Finished", s.finishedPct === null ? "–" : `${s.finishedPct}%`, "Plays that reached 85% of the card"],
      ]}
    />
  );
}

function TopCards({ data, days }: { data: Analytics; days: number }) {
  const { openCard } = useAdmin();
  if (!data.topCards.length) return <Empty>Nothing played {rangeText(days)}.</Empty>;
  return (
    <ol className="adm-top">
      {data.topCards.map((c) => (
        <li key={c.key} className={c.inLibrary ? "adm-open" : undefined} onClick={c.inLibrary ? () => openCard(c.key) : undefined}>
          <Cover url={c.coverUrl} />
          <div>
            <strong>{c.inLibrary ? <CardLink slug={c.key} title={c.title} /> : c.title}</strong>
            <span>{count(c.plays, "play")} · {duration(c.listenSec)}</span>
          </div>
        </li>
      ))}
    </ol>
  );
}

export function Charts({ data: d, metric, days }: { data: Analytics; metric: Metric; days: number }) {
  const chart = { metric, days };
  const every = Math.max(1, Math.ceil(d.series.length / 6));
  const series = d.series.map((p, i) => ({
    ...p,
    label: i % every === 0 ? shortDay(p.date) : "",
    tip:
      d.bucketDays === 1
        ? localDay(p.date).toLocaleDateString(undefined, { weekday: "short", month: "short", day: "numeric" })
        : `${d.bucketDays === 7 ? "Week" : "30 days"} from ${shortDay(p.date)}`,
  }));
  const weekdays = d.byWeekday.map((p, i) => ({ ...p, label: WEEKDAYS[i].slice(0, 3), tip: WEEKDAYS[i] }));
  const hours = d.byHour.map((p, i) => ({ ...p, label: i % 6 === 0 ? hourName(i) : "", tip: `${hourName(i)} to ${hourName((i + 1) % 24)}` }));
  const total = d.status.finished + d.status.partial + d.status.sampled;

  const groups = (rows: Group[], label = (k: string) => k) =>
    rows.length ? (
      <Meters rows={rows.map((r) => ({ label: label(r.key), value: metricValue(r, metric), text: metricText(r, metric) }))} />
    ) : (
      <Empty>Nothing played {rangeText(days)}.</Empty>
    );

  return (
    <>
      <Panel title="Listening over time" className="adm-wide"><Columns points={series} name="Listening over time" {...chart} /></Panel>
      <Panel title="By day of the week"><Columns points={weekdays} name="By day of the week" {...chart} /></Panel>
      <Panel title="By hour of the day"><Columns points={hours} name="By hour of the day" {...chart} /></Panel>
      <Panel title="Most played cards"><TopCards data={d} days={days} /></Panel>
      <div className="adm-stack">
        <Panel title="How far plays get">
          {total ? (
            <Meters
              rows={(Object.keys(STATUS) as Status[]).map((k) => ({
                ...STATUS[k],
                value: d.status[k],
                text: `${d.status[k]} (${Math.round((d.status[k] / total) * 100)}%)`,
              }))}
            />
          ) : (
            <Empty>Nothing played {rangeText(days)}.</Empty>
          )}
        </Panel>
        <Panel title="Listening apps">{groups(d.clients)}</Panel>
        {d.user && <Panel title="Categories">{groups(d.categories, capital)}</Panel>}
      </div>
    </>
  );
}
