import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { YoutubeDetails } from "../admin/system/YoutubeSettings";
import { parseHash } from "../app/route";
import { cardsPageFor, cardsPagesFor } from "../lib/addCards";
import { jobKindLabel, jobTitle, type CardJob } from "../lib/cardJobs";
import { firstPicked, pickedVideosText, youtubeProblem, type Video, type VideoListing, type YoutubeStatus } from "../lib/youtube";
import { StartRows } from "./StartRows";
import { VideoList } from "./VideoList";

const nothing = () => {};
const video = (i: number, extra: Partial<Video> = {}): Video => ({ id: `v${i}`, title: `Song ${i}`, author: "Sam", duration: 240, available: true, reason: null, ...extra });
const videos = (n: number) => Array.from({ length: n }, (_, i) => video(i));
const list = (items: Video[], more = false) => {
  const listing: VideoListing = { kind: "playlist", title: "Songs", author: "Sam", description: "", coverUrl: "/api/admin/youtube/thumb/v0", videos: items, more };
  return renderToStaticMarkup(<VideoList listing={listing} starting={false} problem="" onGet={nothing} />);
};
const boxes = (html: string) => html.match(/<input type="checkbox"[^>]*>/g) ?? [];

describe("the way in", () => {
  const view = (youtube: boolean, admin = true) => renderToStaticMarkup(<StartRows allowed={cardsPagesFor(admin)} admin={admin} youtube={youtube} onFiles={nothing} onPage={nothing} />);

  it("has a row after podcasts when set up, for the server admin only", () => {
    expect(view(true)).toMatch(/Podcasts.*YouTube.*Paste a link.*Audiobookshelf/);
    expect(view(false)).not.toContain("YouTube");
    expect(view(true, false)).not.toContain("YouTube");
    expect(parseHash("#/cards/youtube").cardsPage).toBe("youtube");
    expect(cardsPageFor("youtube", false)).toBe("");
  });
});

describe("the video list", () => {
  it("starts with all ticked up to 50 videos, else none", () => {
    expect(firstPicked(videos(50))).toHaveLength(50);
    expect(firstPicked(videos(51))).toHaveLength(0);
    expect(firstPicked([video(0), video(1, { available: false })])).toEqual(["v0"]);
    expect(boxes(list(videos(2))).every((b) => b.includes("checked"))).toBe(true);
  });

  it("greys out what can't be had, with the reason", () => {
    const html = list([video(0), video(1, { available: false, reason: "Private video" })]);
    expect(html).toContain("4 min · Private video");
    expect(html).toContain("is-off");
    expect(boxes(html)[1]).toContain("disabled");
    for (const text of [">All<", ">Clear<", "1 video, 4 min", "Get audio"]) expect(html).toContain(text);
  });

  it("shows 50 at a time, filters over 20, and says when the list was cut", () => {
    const html = list(videos(60), true);
    expect(boxes(html)).toHaveLength(50);
    for (const text of ["Filter videos", "Show more", "Showing the first 300.", "0 videos"]) expect(html).toContain(text);
    expect(list(videos(20))).not.toContain("Filter videos");
  });

  it("leaves the length out when one is unknown, and has plain words for failures", () => {
    expect(pickedVideosText([video(0), video(1, { duration: null })], new Set(["v0", "v1"]))).toBe("2 videos");
    expect(youtubeProblem(503)).toBe("yt-dlp isn't running.");
    expect(youtubeProblem(400)).toBe("That isn't a YouTube link");
  });
});

describe("the job", () => {
  it("is labelled YouTube", () => {
    const job: CardJob = { id: "j", kind: "source", sourceId: "youtube", status: "running", total: 3, done: 1, counts: { created: 0, exists: 0, error: 0 }, createdAt: 0 };
    expect(jobTitle(job)).toBe("YouTube");
    expect(jobTitle({ ...job, results: [{ itemId: "x", title: "Songs", status: "created" }] })).toBe("Songs");
    expect(jobKindLabel(job)).toBe("YouTube");
  });
});

describe("the System page", () => {
  const status: YoutubeStatus = { configured: true, available: true, version: "2026.12.12", latest: null, checkedAt: null, updatedAt: null, autoUpdate: true, previous: "2026.11.01", busy: null, problem: "It did not start.", blockedUntil: null };
  const view = (extra: Partial<YoutubeStatus> = {}) => renderToStaticMarkup(<YoutubeDetails status={{ ...status, ...extra }} problem="" sending={false} onUpdate={nothing} onRollback={nothing} onAuto={nothing} />);

  it("shows the version, the last problem and the ways to change it", () => {
    const html = view();
    for (const text of [">yt-dlp</h3>", "YouTube audio, version 2026.12.12", "The open source program", 'href="https://github.com/yt-dlp/yt-dlp"', "Opens in a new tab", "Last checked", "Never", "It did not start.", "Update now", "Go back to 2026.11.01", "Update by itself", "Checks once a day"]) expect(html).toContain(text);
    expect(view({ previous: null })).not.toContain("Go back");
    expect(view({ available: false, version: null })).toContain("Not running");
  });
});
