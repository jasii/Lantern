import { useEffect, useRef, useState } from "react";
import { getJson } from "../lib/api";
import { isRunning, JOBS_URL, type CardJob } from "../lib/cardJobs";

/** Follows one job: asks every second while it runs, and once more when it ends. `problem` is a failure to ask, not a failed job. */
export function useJob(jobId: string | null): { job: CardJob | null; problem: string; set: (job: CardJob) => void } {
  const [job, setJob] = useState<CardJob | null>(null);
  const [problem, setProblem] = useState("");
  const running = job === null || isRunning(job);
  const mine = useRef(jobId);
  mine.current = jobId;

  useEffect(() => {
    setJob(null);
    setProblem("");
  }, [jobId]);

  useEffect(() => {
    if (!jobId || !running) return;
    let stale = false;
    const poll = () =>
      getJson<CardJob>(`${JOBS_URL}/${jobId}`).then(
        (next) => {
          if (stale) return;
          setJob(next);
          setProblem("");
        },
        (err: Error) => !stale && setProblem(err.message),
      );
    void poll();
    const timer = setInterval(() => void poll(), 1000);
    return () => {
      stale = true;
      clearInterval(timer);
    };
  }, [jobId, running]);

  return { job, problem, set: setJob };
}
