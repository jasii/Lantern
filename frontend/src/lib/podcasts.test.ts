import { describe, expect, it } from "vitest";
import { failedHeading, jobStatusText, retryLabel, sourceDraft, type CardJob } from "./cardJobs";
import { makeBody, readDraftReply } from "./cardsCreate";
import { EPISODE_MAX, episodeMeta, filterEpisodes, isFeedAddress, newestEpisodes, pickedText, podcastProblem, podcastSearchUrl, refreshHint, toggleEpisode, type Episode } from "./podcasts";

const episode = (id: string, duration: number | null = 600): Episode => ({ id, title: `Episode ${id}`, date: null, duration, size: null, description: "" });
const many = Array.from({ length: 60 }, (_, i) => episode(String(i)));

describe("address or search", () => {
  it("opens http and https text as a feed, and searches for the rest", () => {
    expect(isFeedAddress(" https://example.com/feed.xml ")).toBe(true);
    expect(isFeedAddress("HTTP://example.com/rss")).toBe(true);
    expect(isFeedAddress("story time")).toBe(false);
    expect(isFeedAddress("example.com/feed")).toBe(false);
    expect(podcastSearchUrl(" a & b ")).toBe("/api/admin/podcasts/search?q=a+%26+b");
  });
});

describe("picking episodes", () => {
  it("stops at the limit, and still unticks", () => {
    const full = newestEpisodes(many, 100);
    expect(full.size).toBe(EPISODE_MAX);
    expect(toggleEpisode(full, "55").has("55")).toBe(false);
    expect(toggleEpisode(full, "0").size).toBe(EPISODE_MAX - 1);
    expect([...newestEpisodes(many, 5)]).toEqual(["0", "1", "2", "3", "4"]);
  });

  it("totals the count and length, leaving the length out when one is unknown", () => {
    expect(pickedText([episode("a", 1800), episode("b", 2520)], new Set(["a", "b"]))).toBe("2 episodes, 1 h 12 min");
    expect(pickedText([episode("a"), episode("b", null)], new Set(["a", "b"]))).toBe("2 episodes");
    expect(pickedText([episode("a", 720)], new Set(["a"]))).toBe("1 episode, 12 min");
    expect(pickedText([episode("a")], new Set())).toBe("0 episodes");
  });

  it("filters by title and shows what is known under it", () => {
    expect(filterEpisodes(many, "episode 5").map((e) => e.id)).toContain("5");
    expect(filterEpisodes(many, "nothing")).toEqual([]);
    expect(episodeMeta({ date: null, duration: 720 })).toBe("12 min");
    expect(episodeMeta({ date: 1_700_000_000, duration: null })).toMatch(/2023/);
  });
});

describe("the words", () => {
  it("prefers the server's own message", () => {
    expect(podcastProblem(422, "That isn't a podcast feed")).toBe("That isn't a podcast feed");
    expect(podcastProblem(502)).toBe("Couldn't reach the podcast. Try again.");
    expect(podcastProblem(404)).toBe("No episodes found there.");
    expect(refreshHint(5)).toBe("Swaps in the newest 5 episodes");
    expect(refreshHint(1)).toBe("Swaps in the newest episode");
  });
});

describe("job results", () => {
  const job = (status: CardJob["status"], line: object, total = 9): CardJob => ({ id: "j", kind: "source", status, total, done: total, counts: { created: 0, exists: 0, error: 0 }, createdAt: 0, results: [{ itemId: "x", title: "T", status: "error", ...line }] });
  const failed = [{ title: "a", message: "gone" }, { title: "b", message: "gone" }];

  it("counts failed files and offers to try them again", () => {
    const partly = job("done", { status: "created", draftId: "d", failed });
    expect(failedHeading(partly)).toBe("2 of 8 files didn't download");
    expect(retryLabel(partly)).toBe("Try those again");
    expect(sourceDraft(partly)?.draftId).toBe("d");
  });

  it("offers to try everything again only when the server can", () => {
    expect(retryLabel(job("done", { failed, canRetry: true }))).toBe("Try again");
    expect(retryLabel(job("done", { message: "no" }))).toBe("");
    expect(retryLabel(job("done", { status: "created", draftId: "d", failed: [] }))).toBe("");
  });

  it("says how a refresh ended", () => {
    expect(jobStatusText(job("done", { status: "refreshed", added: 2 }))).toBe("2 new episodes");
    expect(jobStatusText(job("done", { status: "same", message: "No new episodes yet." }))).toBe("No new episodes yet.");
  });
});

describe("a podcast draft", () => {
  it("is known from the draft reply, and asks to be followed", () => {
    expect(readDraftReply({ draftId: "d", tracks: [], podcast: true })?.podcast).toBe(true);
    const form = { title: "T", author: "", category: "", age: "", language: "", description: "" };
    const options = { splitChapters: false, normalise: false, cover: "auto" as const };
    expect(makeBody(form, [], { ...options, followPodcast: true }).followPodcast).toBe(true);
    expect("followPodcast" in makeBody(form, [], options)).toBe(false);
    expect(makeBody(form, [], { ...options, followPodcast: true, autoUpdate: true }).autoUpdate).toBe(true);
    expect("autoUpdate" in makeBody(form, [], { ...options, followPodcast: false, autoUpdate: true })).toBe(false);
  });
});
