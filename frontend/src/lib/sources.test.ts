import { describe, expect, it } from "vitest";
import { importProblem, lengthText, resultMeta, searchProblem, searchUrl, type SourceResult } from "./sources";
import { jobStatusText, sourceDraft, type CardJob } from "./cardJobs";

const result = (extra: Partial<SourceResult> = {}): SourceResult => ({
  id: "1",
  source: "librivox",
  title: "T",
  author: "A",
  description: "",
  language: "English",
  duration: 3900,
  coverUrl: null,
  trackCount: 12,
  ...extra,
});

describe("searchUrl", () => {
  it("encodes and trims the query", () => {
    expect(searchUrl("archive", "  fairy tales & more ", 2)).toBe("/api/admin/sources/search?source=archive&q=fairy+tales+%26+more&page=2");
  });
});

describe("lengthText and resultMeta", () => {
  it("joins time and parts, and skips what is unknown", () => {
    expect(lengthText(result())).toBe("1 h 5 min · 12 parts");
    expect(lengthText(result({ duration: null, trackCount: 1 }))).toBe("1 part");
    expect(lengthText(result({ duration: null, trackCount: null }))).toBe("");
    expect(resultMeta(result({ author: "", duration: null, trackCount: null }))).toBe("English");
  });
});

describe("searchProblem", () => {
  it("names the source when it cannot be reached", () => {
    expect(searchProblem("librivox", 502)).toBe("Couldn't reach LibriVox. Try again.");
    expect(searchProblem("archive", 0)).toBe("Couldn't reach Internet Archive. Try again.");
  });
  it("uses the server's words for other errors", () => {
    expect(searchProblem("archive", 400, "Empty search")).toBe("Empty search");
    expect(searchProblem("archive", 418)).toBe("The search did not work. Try again.");
  });
});

describe("importProblem", () => {
  it("explains a busy server", () => {
    expect(importProblem(409)).toMatch(/already running|is running/);
    expect(importProblem(500)).toBe("The import did not start. Try again.");
  });
});

describe("source jobs", () => {
  const job = (extra: Partial<CardJob> = {}): CardJob => ({ id: "j", kind: "source", status: "running", total: 4, done: 1, counts: { created: 0, exists: 0, error: 0 }, createdAt: 1, ...extra });
  it("reports download progress", () => {
    expect(jobStatusText(job())).toBe("Downloading audio, 1 of 3 files");
  });
  it("hands over the draft when done", () => {
    const done = job({ status: "done", results: [{ itemId: "1", title: "T", status: "created", draftId: "d1", prefill: { title: "T" } }] });
    expect(jobStatusText(done)).toBe("Audio ready to review");
    expect(sourceDraft(done)).toEqual({ draftId: "d1", prefill: { title: "T" } });
  });
  it("hands over nothing on an error", () => {
    const bad = job({ status: "done", results: [{ itemId: "1", title: "T", status: "error", message: "Too big" }] });
    expect(sourceDraft(bad)).toBeNull();
    expect(jobStatusText(bad)).toBe("Not added: Too big");
  });
});
