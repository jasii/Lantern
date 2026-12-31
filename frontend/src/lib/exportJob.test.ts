import { describe, expect, it, vi } from "vitest";
import { fileLabel, isAlreadyRunning, isFinished, jobMessage, percent, pollJob, resumeState, type ExportJob } from "./exportJob";

vi.mock("./api", () => ({ api: vi.fn(), getJson: vi.fn(), sendJson: vi.fn() }));

const job = (over: Partial<ExportJob> = {}): ExportJob => ({ jobId: "j", status: "running", progress: 0.5, step: "Converting", ...over });

describe("export job state", () => {
  it("knows when a job is over", () => {
    expect(["done", "error", "cancelled"].every((s) => isFinished(s as ExportJob["status"]))).toBe(true);
    expect(isFinished("queued")).toBe(false);
    expect(isFinished("running")).toBe(false);
  });

  it("clamps progress into 0..100", () => {
    expect(percent(0.256)).toBe(26);
    expect(percent(-1)).toBe(0);
    expect(percent(7)).toBe(100);
    expect(percent(NaN)).toBe(0);
  });

  it("describes each state", () => {
    expect(jobMessage(job())).toBe("Converting");
    expect(jobMessage(job({ status: "error", error: "No space" }))).toBe("No space");
    expect(jobMessage(job({ status: "cancelled" }))).toContain("canceled");
    expect(jobMessage(job({ status: "done" }))).toContain("ready");
  });

  it("labels the file with its size", () => {
    expect(fileLabel(job({ fileName: "Story.7z", size: 2048 }))).toMatch(/^Story\.7z · /);
    expect(fileLabel(job({ fileName: "Story.7z" }))).toBe("Story.7z");
  });
});

describe("resuming a closed dialog", () => {
  it("watches a running job, shows a finished file, and otherwise starts fresh", () => {
    expect(resumeState(null)).toBe("fresh");
    expect(resumeState(job({ status: "queued" }))).toBe("watch");
    expect(resumeState(job())).toBe("watch");
    expect(resumeState(job({ status: "done" }))).toBe("show");
    expect(resumeState(job({ status: "error" }))).toBe("fresh");
    expect(resumeState(job({ status: "cancelled" }))).toBe("fresh");
  });

  it("recognises the server's already-exporting refusal", () => {
    expect(isAlreadyRunning(new Error("This card is already being exported"))).toBe(true);
    expect(isAlreadyRunning(new Error("ffmpeg is not installed on this server"))).toBe(false);
  });
});

describe("pollJob", () => {
  const wait = () => Promise.resolve();

  it("polls until the job finishes", async () => {
    const answers = [job({ status: "queued" }), job(), job({ status: "done", progress: 1 })];
    const fetchJob = vi.fn(async () => answers.shift()!);
    const seen: string[] = [];
    const last = await pollJob("j", (j) => seen.push(j.status), new AbortController().signal, { fetchJob, wait });
    expect(seen).toEqual(["queued", "running", "done"]);
    expect(last?.status).toBe("done");
  });

  it("stops when aborted", async () => {
    const ctl = new AbortController();
    const fetchJob = vi.fn(async () => (ctl.abort(), job()));
    const onUpdate = vi.fn();
    expect(await pollJob("j", onUpdate, ctl.signal, { fetchJob, wait })).toBeNull();
    expect(onUpdate).not.toHaveBeenCalled();
  });

  it("retries a failed poll, then gives up", async () => {
    const ok = vi.fn().mockRejectedValueOnce(new Error("blip")).mockResolvedValue(job({ status: "done" }));
    expect((await pollJob("j", () => {}, new AbortController().signal, { fetchJob: ok, wait }))?.status).toBe("done");
    const bad = vi.fn().mockRejectedValue(new Error("down"));
    await expect(pollJob("j", () => {}, new AbortController().signal, { fetchJob: bad, wait, retries: 2 })).rejects.toThrow("down");
    expect(bad).toHaveBeenCalledTimes(3);
  });
});
