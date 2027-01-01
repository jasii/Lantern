import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { cardsPagesFor } from "../lib/addCards";
import type { CardJob } from "../lib/cardJobs";
import { FULL_MESSAGE, type PodcastFeed } from "../lib/podcasts";
import { FollowRows } from "../library/PodcastRows";
import { EpisodeList } from "./EpisodeList";
import { ImportResult } from "./ImportJob";
import { PodcastResults } from "./PodcastsView";
import { RefreshSwitch } from "./RefreshSwitch";
import { StartRows } from "./StartRows";

const nothing = () => {};
const feed = (n: number): PodcastFeed => ({
  title: "Night Stories",
  author: "Sam",
  description: "",
  language: "en",
  coverUrl: null,
  more: false,
  episodes: Array.from({ length: n }, (_, i) => ({ id: `e${i}`, title: `Story ${i}`, date: null, duration: 1440, size: null, description: "" })),
});
const list = (n: number, initial: string[] = []) => renderToStaticMarkup(<EpisodeList feed={feed(n)} starting={false} problem="" onGet={nothing} initial={initial} />);
const boxes = (html: string) => html.match(/<input type="checkbox"[^>]*>/g) ?? [];

describe("the start page", () => {
  it("offers podcasts after free stories, to the server admin only", () => {
    const view = (admin: boolean) => renderToStaticMarkup(<StartRows allowed={cardsPagesFor(admin)} admin={admin} onFiles={nothing} onPage={nothing} />);
    expect(view(true)).toMatch(/Free stories.*Podcasts.*Pick episodes.*Audiobookshelf/);
    expect(view(false)).not.toContain("Podcasts");
  });
});

describe("the results and episodes", () => {
  it("lists a podcast found", () => {
    const html = renderToStaticMarkup(<PodcastResults results={[{ id: "1", feedUrl: "https://example.com/f", title: "Night Stories", author: "Sam", coverUrl: null, episodeCount: 12, language: "en" }]} disabled={false} onOpen={nothing} />);
    expect(html).toContain("Sam · 12 episodes");
    expect(html).toContain('aria-label="Episodes of Night Stories"');
  });

  it("names each check box, and shows 50 at a time with a filter over 20", () => {
    const html = list(60, ["e0", "e1", "e2"]);
    expect(boxes(html)).toHaveLength(50);
    expect(html).toContain('aria-label="Story 0, 24 min"');
    for (const text of ["Newest 5", "Newest 10", "Clear", "Filter episodes", "Show more", "3 episodes, 1 h 12 min", "Get episodes"]) expect(html).toContain(text);
    expect(list(20)).not.toContain("Filter episodes");
  });

  it("ticks no more than 50", () => {
    const html = list(60, Array.from({ length: 50 }, (_, i) => `e${i + 10}`));
    expect(html).toContain(FULL_MESSAGE);
    expect(boxes(html).filter((b) => b.includes("disabled"))).toHaveLength(10);
  });
});

describe("failed files", () => {
  const view = (line: object) => {
    const job: CardJob = { id: "j", kind: "source", status: "done", total: 9, done: 9, counts: { created: 0, exists: 0, error: 0 }, createdAt: 0, results: [{ itemId: "x", title: "T", status: "error", ...line }] };
    return renderToStaticMarkup(<ImportResult job={job} busy={false} onRetry={nothing} onReview={nothing} onDone={nothing} />);
  };
  const failed = [{ title: "Chapter 3", message: "Not audio" }];

  it("names them, and lets the person go on", () => {
    const html = view({ status: "created", draftId: "d", failed });
    for (const text of ["1 of 8 files didn", "Chapter 3", "Not audio", "Try those again", "Review and make"]) expect(html).toContain(text);
  });

  it("tries all again when nothing worked", () => {
    const html = view({ message: "Nothing downloaded", failed, canRetry: true });
    expect(html).toContain("Try again");
    expect(html).not.toContain("Review and make");
  });
});

describe("refreshing", () => {
  it("turns the switch off for a split card", () => {
    expect(renderToStaticMarkup(<RefreshSwitch checked auto={false} splitting={false} onChange={nothing} onAuto={nothing} />)).toContain('aria-checked="true"');
    const html = renderToStaticMarkup(<RefreshSwitch checked auto splitting onChange={nothing} onAuto={nothing} />);
    expect(html).toContain('aria-checked="false"');
    expect(html).toContain("disabled");
    expect(html).toContain("Only whole episodes can be refreshed.");
  });

  it("offers automatic updates only for a card that can be refreshed", () => {
    const view = (checked: boolean, splitting = false) => renderToStaticMarkup(<RefreshSwitch checked={checked} auto={false} splitting={splitting} onChange={nothing} onAuto={nothing} />);
    expect(view(true)).toContain("Add new episodes automatically");
    expect(view(false)).not.toContain("Add new episodes automatically");
    expect(view(true, true)).not.toContain("Add new episodes automatically");
  });

  it("offers its rows on a followed card", () => {
    const html = renderToStaticMarkup(<FollowRows slug="s" keep={5} auto onRefreshed={nothing} onStopped={nothing} />);
    expect(html).toContain('aria-checked="true"');
    for (const text of ["Get newest episodes", "Swaps in the newest 5 episodes", "Add new episodes automatically", "Stop refreshing"]) expect(html).toContain(text);
  });
});
