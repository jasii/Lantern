import { describe, expect, it } from "vitest";
import type { Card } from "../lib/types";
import { manifestToCard, newerProgress, offlineLibrary } from "./convert";
import type { ManifestCard, OfflineRules } from "./types";

const saved = (slug: string, chapters = false): ManifestCard => ({
  slug,
  cardId: `id-${slug}`,
  title: `Book ${slug}`,
  author: "Someone",
  version: "v1",
  coverUrl: `/cache/${slug}/cover.jpg`,
  sizeBytes: 1000,
  files: [{ n: 1, url: `/api/audio/${slug}/1`, sizeBytes: 1000 }],
  tracks: chapters
    ? [
        { n: 1, title: "One", url: `/api/audio/${slug}/1`, duration: 100, startSec: 0, endSec: 100, sizeBytes: null },
        { n: 2, title: "Two", url: `/api/audio/${slug}/1`, duration: 150, startSec: 100, endSec: 250, sizeBytes: null },
      ]
    : [{ n: 1, title: "T1", url: `/api/audio/${slug}/1`, duration: 60, startSec: null, endSec: null, sizeBytes: 1000 }],
});

const rules = (over: Partial<OfflineRules> = {}): OfflineRules => ({
  restricted: true, dailyLimitMinutes: null, quietStart: null, quietEnd: null, storyLock: false, storyLockSlug: null,
  curated: false, remainingTodaySeconds: null, listenedTodaySeconds: 0, serverTime: 0, utcOffsetMinutes: 0, ...over,
});

describe("manifestToCard", () => {
  it("keeps chapter marks and drops null ones", () => {
    const c = manifestToCard(saved("a", true));
    expect(c.tracks.map((t) => [t.num, t.startSec, t.endSec])).toEqual([[1, 0, 100], [2, 100, 250]]);
    expect(c.totalDuration).toBe(250);
    expect(manifestToCard(saved("b")).tracks[0]).not.toHaveProperty("startSec");
  });
});

describe("offlineLibrary", () => {
  const online = [{ slug: "a", card: { Title: "Book a", Description: "About a" }, progress: { track_num: 1, position_sec: 5, updated_at: 10 } }, { slug: "z" }] as unknown as Card[];

  it("shows only saved books, with details from the last online copy", () => {
    const cards = offlineLibrary(online, [saved("a"), saved("b")], null, true);
    expect(cards.map((c) => c.slug)).toEqual(["a", "b"]);
    expect(cards[0].card?.Description).toBe("About a");
  });

  it("prefers progress made offline when it is newer", () => {
    const cards = offlineLibrary(online, [saved("a")], null, true, { a: { track_num: 1, position_sec: 30, updated_at: 20 } });
    expect(cards[0].progress?.position_sec).toBe(30);
    expect(newerProgress({ track_num: 1, position_sec: 1, updated_at: 5 }, { track_num: 1, position_sec: 2, updated_at: 1 })?.position_sec).toBe(1);
  });

  it("applies the story lock to a child", () => {
    const r = rules({ storyLock: true, storyLockSlug: "b" });
    expect(offlineLibrary(online, [saved("a"), saved("b")], r, false).map((c) => c.slug)).toEqual(["b"]);
    expect(offlineLibrary(online, [saved("a"), saved("b")], r, true)).toHaveLength(2);
  });
});
