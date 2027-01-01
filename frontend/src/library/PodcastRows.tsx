import { useEffect, useRef, useState } from "react";
import { api, getJson, sendJson } from "../lib/api";
import { isRunning, jobProblem, jobStatusText, percentDone } from "../lib/cardJobs";
import { AUTO_HINT, AUTO_LABEL, newEpisodesText, podcastCardUrl, refreshHint, type PodcastCard } from "../lib/podcasts";
import { ConfirmDialog, ProgressBar, Switch } from "../cards/bits";
import { RowBody } from "../cards/rows";
import { useJob } from "../cards/useJob";

/** "Get newest episodes", "Add new episodes automatically" and "Stop refreshing", for a card that follows a podcast; nothing for any other card. The server admin only. */
export function PodcastRows({ slug, onRefreshed }: { slug: string; onRefreshed: () => void }) {
  const [card, setCard] = useState<PodcastCard | null>(null);

  useEffect(() => {
    let stale = false;
    // Only extra rows: a card that cannot be asked about simply has none.
    getJson<PodcastCard>(podcastCardUrl(slug)).then((c) => !stale && setCard(c), () => {});
    return () => {
      stale = true;
    };
  }, [slug]);

  if (!card?.follows) return null;
  return <FollowRows slug={slug} keep={card.keep} auto={card.autoUpdate} onRefreshed={onRefreshed} onStopped={() => setCard({ ...card, follows: false })} />;
}

export function FollowRows({ slug, keep, auto: autoAtFirst, onRefreshed, onStopped }: { slug: string; keep: number; auto: boolean; onRefreshed: () => void; onStopped: () => void }) {
  const [jobId, setJobId] = useState<string | null>(null);
  const [starting, setStarting] = useState(false);
  const [problem, setProblem] = useState("");
  const [asking, setAsking] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [auto, setAuto] = useState(autoAtFirst);
  const [savingAuto, setSavingAuto] = useState(false);
  const { job, problem: askProblem } = useJob(jobId);
  const running = starting || (!!jobId && (job === null || isRunning(job)));
  const line = job && !isRunning(job) ? job.results?.[0] : undefined;

  const told = useRef(onRefreshed);
  told.current = onRefreshed;
  useEffect(() => {
    if (line?.status === "refreshed") told.current();
  }, [line?.status, jobId]);

  const refresh = async () => {
    setStarting(true);
    setProblem("");
    setJobId(null);
    try {
      setJobId((await sendJson<{ jobId: string }>(`${podcastCardUrl(slug)}/refresh`, "POST", {})).jobId);
    } catch (err) {
      setProblem((err as Error).message);
    }
    setStarting(false);
  };

  const changeAuto = async (next: boolean) => {
    setSavingAuto(true);
    setProblem("");
    setAuto(next);
    try {
      setAuto((await sendJson<PodcastCard>(`${podcastCardUrl(slug)}/auto`, "PUT", { autoUpdate: next })).autoUpdate);
    } catch (err) {
      setAuto(!next);
      setProblem((err as Error).message);
    }
    setSavingAuto(false);
  };

  const stop = async () => {
    setStopping(true);
    try {
      const res = await api(`${podcastCardUrl(slug)}/follow`, { method: "DELETE" });
      if (!res.ok) throw new Error();
      onStopped();
    } catch {
      setProblem("Could not stop refreshing. Try again.");
      setStopping(false);
      setAsking(false);
    }
  };

  let said = refreshHint(keep);
  if (running) said = job ? jobStatusText(job) : "Getting ready";
  else if (line?.status === "refreshed") said = newEpisodesText(line.added ?? 0);
  else if (line?.status === "same") said = line.message || "No new episodes yet.";
  const failed = problem || askProblem || (job && !running && line?.status !== "refreshed" && line?.status !== "same" ? jobProblem(job) || jobStatusText(job) : "");

  return (
    <div className="cc-box cc-follow">
      <button type="button" className="cc-row" disabled={running} onClick={() => void refresh()}>
        <RowBody icon="refresh" title="Get newest episodes" hint={<span role="status">{said}</span>} />
      </button>
      {running && <div className="cc-follow-note"><ProgressBar percent={job ? percentDone(job) : 0} label="Getting newest episodes" valueText={said} /></div>}
      {failed && <p className="form-error cc-follow-note" role="alert">{failed}</p>}
      <Switch checked={auto} disabled={savingAuto} onChange={(next) => void changeAuto(next)} label={AUTO_LABEL} hint={AUTO_HINT} />
      <button type="button" className="cc-row" disabled={running} onClick={() => setAsking(true)}>
        <RowBody icon="trash" title="Stop refreshing" hint="The card stays as it is" />
      </button>
      {asking && (
        <ConfirmDialog title="Stop refreshing?" confirm="Stop refreshing" cancel="Cancel" busy={stopping} onConfirm={() => void stop()} onCancel={() => setAsking(false)}>
          The card stays as it is. You can't turn refreshing back on for it.
        </ConfirmDialog>
      )}
    </div>
  );
}
