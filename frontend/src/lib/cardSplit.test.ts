import { describe, expect, it } from "vitest";
import type { EditTrack } from "./cardsCreate";
import { anySplit, detailsHint, looksLikeBooks, planBody, soundHint, trackTimeLabel, usedCover, willSplit } from "./cardSplit";

const chapters = Array.from({ length: 9 }, (_, i) => ({ title: `C${i}`, start: i * 300, end: (i + 1) * 300 }));
const track = (extra: Partial<EditTrack> = {}): EditTrack => ({ id: "a", name: "a.mp3", duration: 192, guess: "a", title: " A ", chapters: [], fileChapters: [], splitMarks: false, split: null, iconNum: null, ...extra });

describe("splitting", () => {
  it("follows the switch unless the track has its own choice", () => {
    expect(willSplit({ split: null }, true)).toBe(true);
    expect(willSplit({ split: false }, true)).toBe(false);
    expect(willSplit({ split: true }, false)).toBe(true);
    expect(anySplit([{ split: null }, { split: true }], false)).toBe(true);
    expect(anySplit([{ split: false }], true)).toBe(false);
  });

  it("asks the plan for the titles and choices", () => {
    expect(planBody([track({ split: true })], false)).toEqual({ tracks: [{ id: "a", title: "A", split: true }], splitChapters: false });
  });
});

describe("row labels", () => {
  it("shows the time, the chapters or the pieces", () => {
    expect(trackTimeLabel(track(), false)).toBe("3:12");
    const book = track({ duration: 2760, fileChapters: chapters });
    expect(trackTimeLabel(book, false)).toBe("46 min, 9 chapters");
    expect(trackTimeLabel(book, false, 9)).toBe("46 min, 9 chapters");
    expect(trackTimeLabel(book, true, 9)).toBe("9 tracks");
    expect(trackTimeLabel(track({ split: true }), false, 6)).toBe("6 tracks");
    expect(trackTimeLabel(track({ split: true }), false, 1)).toBe("3:12");
  });

  it("says what the Details and Sound rows hold", () => {
    const empty = { category: "", age: "", language: "", description: "" };
    expect(detailsHint(empty)).toBe("Category, age, language");
    expect(detailsHint({ ...empty, category: "Music", age: "4-7", language: "English" })).toBe("Music, ages 4-7, English");
    expect(detailsHint({ ...empty, description: "Hi" })).toBe("Description added");
    expect(soundHint({ normalise: true, splitChapters: true, ownSplits: 2 })).toBe("Loudness evened out, Split by chapters");
    expect(soundHint({ normalise: false, splitChapters: false, ownSplits: 1 })).toBe("1 track split");
    expect(soundHint({ normalise: false, splitChapters: false, ownSplits: 0 })).toBe("Files kept as they are");
  });
});

describe("separate books", () => {
  const long = { duration: 1300 };
  it("needs two or more files, all long, none removed", () => {
    expect(looksLikeBooks([long, long], 0)).toBe(true);
    expect(looksLikeBooks([long], 0)).toBe(false);
    expect(looksLikeBooks([long, { duration: 1200 }], 0)).toBe(false);
    expect(looksLikeBooks([long, long], 1)).toBe(false);
    expect(looksLikeBooks(Array(51).fill(long), 0)).toBe(false);
  });
});

describe("usedCover", () => {
  it("picks the uploaded cover, else the audio's, else a made one", () => {
    expect(usedCover("auto", { available: true, source: "upload" })).toBe("upload");
    expect(usedCover("auto", { available: true, source: "embedded" })).toBe("embedded");
    expect(usedCover("auto", { available: false, source: null })).toBe("generated");
    expect(usedCover("none", { available: true, source: "upload" })).toBe("none");
  });
});
