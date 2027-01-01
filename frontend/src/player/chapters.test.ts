import { describe, expect, it } from "vitest";
import type { Card, Track } from "../lib/types";
import { chapterEnded, chapterIndexAt, followsDirectly, movedTrack, toFileTime, toTrackTime, trackEnd, trackLength, trackStart, untilChapterEnd } from "./chapters";

const t = (num: number, startSec?: number, endSec?: number, url = "/api/audio/ab/1"): Track => ({
  num, title: `Ch ${num}`, duration: (endSec ?? 100) - (startSec ?? 0), audioUrl: url, startSec, endSec,
});
const ch1 = t(1, 0, 100);
const ch2 = t(2, 100, 250);
const whole = t(1);

describe("chapter tracks", () => {
  it("plain tracks play whole", () => {
    expect(trackStart(whole)).toBe(0);
    expect(trackEnd(whole)).toBeNull();
    expect(toTrackTime(whole, 42)).toBe(42);
    expect(toFileTime(whole, 42)).toBe(42);
    expect(chapterEnded(whole, 9999)).toBe(false);
    expect(untilChapterEnd(whole, 5)).toBeNull();
  });

  it("maps chapter time to file time and back", () => {
    expect(toFileTime(ch2, 10)).toBe(110);
    expect(toTrackTime(ch2, 110)).toBe(10);
    expect(toTrackTime(ch2, 90)).toBe(0);
    expect(toTrackTime(ch2, 400)).toBe(150);
    expect(toFileTime(ch2, 999)).toBe(250);
    expect(toFileTime(ch2, -5)).toBe(100);
  });

  it("knows the chapter length", () => {
    expect(trackLength(ch2, 1000)).toBe(150);
    expect(trackLength(whole, 321)).toBe(321);
    expect(trackLength(whole, NaN)).toBe(100);
  });

  it("detects the end of a chapter", () => {
    expect(chapterEnded(ch1, 99)).toBe(false);
    expect(chapterEnded(ch1, 99.97)).toBe(true);
    expect(untilChapterEnd(ch1, 90)).toBe(10);
    expect(untilChapterEnd(ch1, 120)).toBe(0);
  });

  it("moves on without a seek when chapters touch", () => {
    expect(followsDirectly(ch1, ch2)).toBe(true);
    expect(followsDirectly(ch2, ch1)).toBe(false);
    expect(followsDirectly(ch1, t(2, 100, 250, "/api/audio/ab/2"))).toBe(false);
    expect(followsDirectly(whole, ch2)).toBe(false);
  });

  it("finds the chapter at a file position", () => {
    const card = { tracks: [ch1, ch2] } as Card;
    expect(chapterIndexAt(card, 5)).toBe(0);
    expect(chapterIndexAt(card, 100)).toBe(1);
    expect(chapterIndexAt(card, 249)).toBe(1);
    expect(chapterIndexAt({ tracks: [whole] } as Card, 5)).toBe(-1);
  });
});

describe("a rearranged card", () => {
  const card = (tracks: Track[]): Card => ({ slug: "s", archiveName: "s", archiveSize: 1, downloadUrl: "", tracks });

  it("finds the chapter that holds a time whatever the order", () => {
    const swapped = card([t(1, 100, 250), t(2, 0, 100)]);
    expect(chapterIndexAt(swapped, 50)).toBe(1);
    expect(chapterIndexAt(swapped, 120)).toBe(0);
  });

  it("finds the track that was playing again", () => {
    const next = card([t(1, 100, 250), t(2, 0, 100)]);
    expect(movedTrack(ch1, next, [2, 1])).toBe(1);
    expect(movedTrack({ ...ch2, title: "renamed" }, next, [2, 1])).toBe(0);
    expect(movedTrack({ ...ch1, duration: 999 }, next, [2, 1])).toBe(-1);
  });
});
