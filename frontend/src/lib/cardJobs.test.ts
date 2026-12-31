import { describe, expect, it } from "vitest";
import { jobFailed, jobKindLabel, jobProblem, jobStatusText, jobTitle, mayNeedAttention, needsAttention, openableSlug, percentDone, stripJobs, type CardJob } from "./cardJobs";

const job = (id: string, extra: Partial<CardJob> = {}): CardJob => ({
  id,
  kind: "create",
  status: "done",
  total: 3,
  done: 3,
  counts: { created: 1, exists: 0, error: 0 },
  createdAt: 100,
  ...extra,
});

describe("stripJobs", () => {
  it("lists running jobs first, then failed ones, and leaves successes out", () => {
    const jobs = [
      job("ok", { createdAt: 5, finishedAt: 6 }),
      job("bad-old", { counts: { created: 0, exists: 0, error: 1 }, createdAt: 1, finishedAt: 2 }),
      job("run", { status: "running", createdAt: 50 }),
      job("bad-new", { status: "interrupted", createdAt: 60, finishedAt: 70 }),
    ];
    expect(stripJobs(jobs).map((j) => j.id)).toEqual(["run", "bad-new", "bad-old"]);
  });

  it("keeps a finished free source that waits for review", () => {
    const waiting = job("src", { kind: "source", results: [{ itemId: "i", title: "T", status: "created", draftId: "d1" }] });
    expect(needsAttention(waiting)).toBe(true);
    expect(stripJobs([waiting]).map((j) => j.id)).toEqual(["src"]);
  });

  it("drops dismissed finished jobs but never a running one", () => {
    const jobs = [job("bad", { status: "interrupted" }), job("run", { status: "running" })];
    expect(stripJobs(jobs, new Set(["bad", "run"])).map((j) => j.id)).toEqual(["run"]);
  });

  it("does not list a finished card or a stopped one", () => {
    expect(needsAttention(job("a"))).toBe(false);
    expect(needsAttention(job("b", { status: "cancelled" }))).toBe(false);
  });

  it("asks for results only of failed jobs and finished sources", () => {
    expect(mayNeedAttention(job("a"))).toBe(false);
    expect(mayNeedAttention(job("b", { kind: "source" }))).toBe(true);
    expect(mayNeedAttention(job("c", { status: "running", kind: "source" }))).toBe(false);
  });
});

describe("progress", () => {
  it("is a percentage that never leaves 0 to 100", () => {
    expect(percentDone({ done: 1, total: 4 })).toBe(25);
    expect(percentDone({ done: 5, total: 4 })).toBe(100);
    expect(percentDone({ done: 0, total: 0 })).toBe(0);
  });
});

describe("text", () => {
  it("says what a create job is doing", () => {
    expect(jobStatusText(job("a", { status: "running", done: 2, total: 5 }))).toBe("Converting audio, 2 of 4 tracks");
    expect(jobStatusText(job("a", { status: "running", done: 0, total: 1 }))).toBe("Getting ready");
  });

  it("says how a create job ended", () => {
    const made = job("a", { results: [{ itemId: "d", title: "Bear", status: "created", slug: "bear" }] });
    expect(jobStatusText(made)).toBe("Card ready");
    expect(jobTitle(made)).toBe("Card from audio: Bear");
    const bad = job("b", { counts: { created: 0, exists: 0, error: 1 }, results: [{ itemId: "d", title: "Bear", status: "error", message: "No space" }] });
    expect(jobStatusText(bad)).toBe("Not made: No space");
    expect(jobProblem(bad)).toBe("No space");
    expect(jobFailed(bad)).toBe(true);
    expect(jobStatusText(job("c", { status: "cancelled" }))).toMatch(/^Stopped/);
  });

  it("counts books for an import", () => {
    const run = job("i", { kind: "import", status: "running", done: 1, total: 3 });
    expect(jobStatusText(run)).toBe("1 of 3 books done");
    expect(jobTitle(run)).toBe("Import from Audiobookshelf");
    expect(jobStatusText(job("i", { kind: "import", counts: { created: 2, exists: 0, error: 1 } }))).toBe("2 cards made, 1 failed");
  });
});

describe("original card jobs", () => {
  const book = (extra: Partial<CardJob> = {}) => job("o", { kind: "original", ...extra });

  it("says what the job is and how far it got", () => {
    expect(jobTitle(book())).toBe("Book from a card");
    expect(jobTitle(book({ results: [{ itemId: "c", title: "Moon", status: "created" }] }))).toBe("Book from a card: Moon");
    expect(jobKindLabel(book())).toBe("From a card");
    expect(jobTitle(book({ kind: "source", sourceId: "podcast" }))).toBe("Podcast");
    expect(jobKindLabel({ kind: "source", sourceId: "podcast-refresh" })).toBe("Podcast");
    expect(jobKindLabel({ kind: "source", sourceId: "archive" })).toBe("Free source");
    expect(jobStatusText(book({ status: "running", done: 0, total: 1 }))).toBe("Getting ready");
    expect(jobStatusText(book({ status: "running", done: 2, total: 5 }))).toBe("Downloading audio, 2 of 4 tracks");
  });

  it("says how it ended", () => {
    expect(jobStatusText(book({ results: [{ itemId: "c", title: "Moon", status: "created" }] }))).toBe("Book ready");
    expect(jobStatusText(book({ results: [{ itemId: "c", title: "Moon", status: "error", message: "A track is missing." }] }))).toBe("Not added: A track is missing.");
    expect(jobStatusText(book({ status: "cancelled" }))).toBe("Stopped. Nothing was kept.");
    expect(jobStatusText(book({ status: "interrupted" }))).toBe("Stopped early when the server restarted. Hold the card to your phone again, or paste its link again.");
  });

  it("asks for a look only when it failed", () => {
    expect(needsAttention(book())).toBe(false);
    expect(mayNeedAttention(book())).toBe(false);
    expect(needsAttention(book({ status: "interrupted" }))).toBe(true);
    expect(needsAttention(book({ counts: { created: 0, exists: 0, error: 1 } }))).toBe(true);
  });
});

describe("openableSlug", () => {
  it("opens a card only when exactly one was made", () => {
    expect(openableSlug({ results: [{ itemId: "a", title: "A", status: "created", slug: "aaa" }] })).toBe("aaa");
    expect(openableSlug({ results: [{ itemId: "a", title: "A", status: "created", slug: "aaa" }, { itemId: "b", title: "B", status: "created", slug: "bbb" }] })).toBe("");
    expect(openableSlug({ results: [{ itemId: "a", title: "A", status: "error" }] })).toBe("");
    expect(openableSlug({})).toBe("");
  });
});

describe("sent for approval", () => {
  const sent = (kind: CardJob["kind"]) =>
    job("w", { kind, counts: { created: 0, exists: 0, error: 0, waiting: 1 }, results: [{ itemId: "i", title: "", status: "waiting", submissionId: "s" }] });

  it("is a success with no book to open", () => {
    for (const kind of ["create", "original"] as const) {
      expect(jobStatusText(sent(kind))).toBe("Sent for approval");
      expect(jobFailed(sent(kind))).toBe(false);
      expect(jobProblem(sent(kind))).toBe("");
      expect(openableSlug(sent(kind))).toBe("");
      expect(needsAttention(sent(kind))).toBe(true);
    }
  });
});

describe("a copy of a card", () => {
  const copy = (extra: Partial<CardJob> = {}) => job("d", { kind: "duplicate", ...extra });

  it("says how far the audio is, then that it is ready", () => {
    expect(jobStatusText(copy({ status: "running", total: 13, done: 3 }))).toBe("Copying audio, 3 of 12 files");
    expect(jobStatusText(copy({ results: [{ itemId: "i", title: "T", status: "created", draftId: "d1" }] }))).toBe("Copy ready");
    expect(jobStatusText(copy({ results: [{ itemId: "i", title: "T", status: "error", message: "No space." }] }))).toBe("Not copied: No space.");
    expect(jobTitle(copy())).toBe("Copy of a card");
    expect(jobKindLabel(copy())).toBe("Copy");
  });

  it("waits to be looked over", () => {
    const waiting = copy({ results: [{ itemId: "i", title: "T", status: "created", draftId: "d1" }] });
    expect(mayNeedAttention(copy())).toBe(true);
    expect(needsAttention(waiting)).toBe(true);
  });
});
