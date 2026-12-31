import { describe, expect, it, vi } from "vitest";
import { ARCHIVE_CHOICES, copyMessage, copyRun, editedDownloadUrl, type CopyDeps } from "./editedArchive";
import type { ExportJob } from "./exportJob";

vi.mock("./api", () => ({ api: vi.fn(), getJson: vi.fn(), sendJson: vi.fn() }));

const job = (over: Partial<ExportJob> = {}): ExportJob => ({ jobId: "j", status: "running", progress: 0.5, step: "Packing", ...over });
const deps = (over: Partial<CopyDeps> = {}) => ({
  start: vi.fn(async () => ({ jobId: "j" })),
  fetchJob: vi.fn(async () => job({ status: "done", progress: 1 })),
  cancel: vi.fn(async () => ({})),
  wait: () => Promise.resolve(),
  ...over,
});
const on = () => ({ job: vi.fn(), error: vi.fn() });

describe("edited copy wording", () => {
  it("offers my edits first", () => {
    expect(ARCHIVE_CHOICES.map((c) => c.choice)).toEqual(["edited", "original"]);
  });

  it("talks about the copy, not an export", () => {
    expect(copyMessage(job())).toBe("Making your copy…");
    expect(copyMessage(job({ status: "done" }))).toContain("ready");
    expect(copyMessage(job({ status: "error", error: "Not enough space" }))).toBe("Not enough space");
    for (const status of ["queued", "running", "done", "error", "cancelled"] as const) expect(copyMessage(job({ status }))).not.toMatch(/export/i);
  });

  it("builds the download address", () => {
    expect(editedDownloadUrl("a b")).toBe("/api/edited-archives/a%20b/download");
  });
});

describe("copyRun", () => {
  it("starts, reports the queue and polls until done", async () => {
    const d = deps();
    const seen = on();
    await copyRun("card", seen, d).done;
    expect(d.start).toHaveBeenCalledWith("card");
    expect(seen.job.mock.calls.map(([j]) => j.status)).toEqual(["queued", "done"]);
  });

  it("cancels a job whose start had not answered when stopped", async () => {
    let answer!: (value: { jobId: string }) => void;
    const d = deps({ start: vi.fn(() => new Promise<{ jobId: string }>((r) => (answer = r))) });
    const seen = on();
    const run = copyRun("card", seen, d);
    run.stop();
    expect(d.cancel).not.toHaveBeenCalled();
    answer({ jobId: "late" });
    await run.done;
    expect(d.cancel).toHaveBeenCalledWith("late");
    expect(d.fetchJob).not.toHaveBeenCalled();
    expect(seen.job).not.toHaveBeenCalled();
  });

  it("cancels a job stopped while it works", async () => {
    const d = deps({ fetchJob: vi.fn(async () => job()), wait: () => new Promise<void>(() => {}) });
    const run = copyRun("card", on(), d);
    await vi.waitFor(() => expect(d.fetchJob).toHaveBeenCalled());
    run.stop();
    run.stop();
    expect(d.cancel).toHaveBeenCalledTimes(1);
  });

  it("leaves the file alone once the download started", async () => {
    const d = deps();
    const run = copyRun("card", on(), d);
    await run.done;
    run.keep();
    run.stop();
    expect(d.cancel).not.toHaveBeenCalled();
  });

  it("passes on the server's refusal", async () => {
    const d = deps({ start: vi.fn(async () => Promise.reject(new Error("Downloads are turned off"))) });
    const seen = on();
    const run = copyRun("card", seen, d);
    await run.done;
    run.stop();
    expect(seen.error).toHaveBeenCalledWith("Downloads are turned off");
    expect(d.cancel).not.toHaveBeenCalled();
  });
});
