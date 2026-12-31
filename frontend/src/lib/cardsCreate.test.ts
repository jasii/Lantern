import { describe, expect, it } from "vitest";
import {
  anyChapters,
  coverDraftOf,
  defaultIconNum,
  durationText,
  errorDetail,
  isAudioOrZip,
  makeBlocker,
  makeBody,
  mergeTracks,
  readDraftReply,
  reorder,
  shownIconNum,
  sizeText,
  sortOutFiles,
  totalDuration,
  trackCount,
  uploadProblem,
  withPrefill,
  type EditTrack,
  type ServerTrack,
} from "./cardsCreate";

const server = (id: string, title = id, extra: Partial<ServerTrack> = {}): ServerTrack => ({ id, name: `${id}.mp3`, duration: 60, title, hasChapters: false, chapters: [], ...extra });
const edit = (id: string, extra: Partial<EditTrack> = {}): EditTrack => ({ id, name: `${id}.mp3`, duration: 60, guess: id, title: id, chapters: [], fileChapters: [], splitMarks: false, split: null, iconNum: null, ...extra });
const two = [{ title: "x", start: 0, end: 1 }, { title: "y", start: 1, end: 2 }];

describe("files", () => {
  it("takes audio and zips, not other files", () => {
    expect(isAudioOrZip({ name: "a.MP3" })).toBe(true);
    expect(isAudioOrZip({ name: "book.zip" })).toBe(true);
    expect(isAudioOrZip({ name: "notes.txt" })).toBe(false);
  });

  it("sorts by name with numbers as numbers and names what it left out", () => {
    const { accepted, skipped } = sortOutFiles([{ name: "10 end.mp3" }, { name: "2 mid.mp3" }, { name: "cover.jpg" }, { name: ".DS_Store" }, { name: "1 start.mp3" }]);
    expect(accepted.map((f) => f.name)).toEqual(["1 start.mp3", "2 mid.mp3", "10 end.mp3"]);
    expect(skipped).toEqual(["cover.jpg"]);
  });
});

describe("mergeTracks", () => {
  it("starts from the server's tracks, titled with its guess", () => {
    const tracks = mergeTracks([], [server("a", "Chapter A", { hasChapters: true, chapters: two })]);
    expect(tracks[0]).toMatchObject({ id: "a", title: "Chapter A", guess: "Chapter A", iconNum: null, split: null, chapters: two, fileChapters: two, splitMarks: false });
  });

  it("keeps edits and order, adds new tracks last, and does not bring back a removed one", () => {
    const current = [edit("b", { title: "My B", iconNum: 7 }), edit("a")];
    const next = mergeTracks(current, [server("a"), server("b"), server("c"), server("d")], new Set(["d"]));
    expect(next.map((t) => t.id)).toEqual(["b", "a", "c"]);
    expect(next[0]).toMatchObject({ title: "My B", iconNum: 7 });
  });
});

describe("marks from the server", () => {
  const marks = [{ title: "Part 1", start: 0, end: 30 }, { title: "Part 2", start: 30, end: 60 }, { title: "Part 3", start: 60, end: 90 }];

  it("replaces the chapters of a known track and remembers the file's own", () => {
    const [now] = mergeTracks([edit("a", { title: "Mine", chapters: two, fileChapters: two })], [server("a", "a", { chapters: marks, splitMarks: true })]);
    expect(now).toMatchObject({ title: "Mine", chapters: marks, fileChapters: two, splitMarks: true });
  });

  it("splits a track that comes with marks", () => {
    const [now] = mergeTracks([], [server("a", "a", { chapters: marks, splitMarks: true })]);
    expect(now).toMatchObject({ split: true, fileChapters: [] });
  });
});

describe("reorder", () => {
  it("moves an item and clamps", () => {
    expect(reorder(["a", "b", "c"], 0, 2)).toEqual(["b", "c", "a"]);
    expect(reorder(["a", "b", "c"], 2, -4)).toEqual(["c", "a", "b"]);
    expect(reorder(["a", "b"], 1, 1)).toEqual(["a", "b"]);
    expect(reorder(["a", "b"], 5, 0)).toEqual(["a", "b"]);
  });

  it("leaves the original list alone", () => {
    const list = ["a", "b"];
    reorder(list, 0, 1);
    expect(list).toEqual(["a", "b"]);
  });
});

describe("text", () => {
  it("writes durations", () => {
    expect(durationText(0)).toBe("0 s");
    expect(durationText(45)).toBe("45 s");
    expect(durationText(200)).toBe("3 min 20 s");
    expect(durationText(1800)).toBe("30 min");
    expect(durationText(3900)).toBe("1 h 5 min");
    expect(durationText(7200)).toBe("2 h");
  });

  it("adds up durations and counts tracks", () => {
    expect(totalDuration([{ duration: 30 }, { duration: 90 }])).toBe(120);
    expect(trackCount(1)).toBe("1 track");
    expect(trackCount(12)).toBe("12 tracks");
  });

  it("writes sizes", () => {
    expect(sizeText(100)).toBe("1 KB");
    expect(sizeText(5 * 1024 ** 2)).toBe("5.0 MB");
    expect(sizeText(1.5 * 1024 ** 3)).toBe("1.5 GB");
  });
});

describe("makeBlocker", () => {
  it("asks for audio, then a title", () => {
    expect(makeBlocker({ title: "", tracks: 0, uploading: false })).toBe("Add audio");
    expect(makeBlocker({ title: "", tracks: 2, uploading: false })).toBe("Add a title");
    expect(makeBlocker({ title: "  ", tracks: 2, uploading: false })).toBe("Add a title");
    expect(makeBlocker({ title: "Bear", tracks: 2, uploading: false })).toBe("");
  });

  it("waits for uploads", () => {
    expect(makeBlocker({ title: "Bear", tracks: 2, uploading: true })).toMatch(/finish uploading/);
    expect(makeBlocker({ title: "Bear", tracks: 0, uploading: true })).toMatch(/finish uploading/);
  });
});

describe("icons", () => {
  it("defaults to the position's number, up to 100", () => {
    expect(defaultIconNum(3)).toBe(3);
    expect(defaultIconNum(140)).toBe(100);
    expect(shownIconNum({ iconNum: null }, 4)).toBe(4);
    expect(shownIconNum({ iconNum: 9 }, 4)).toBe(9);
  });
});

describe("makeBody", () => {
  const form = { title: " Bear ", author: " A ", category: "", age: "4-7", language: "English", description: " Hi " };
  it("trims text, keeps order and icon choices, and maps the cover", () => {
    const body = makeBody(form, [edit("b", { title: " Two ", iconNum: 5, split: true }), edit("a", { title: " " })], { splitChapters: true, normalise: false, cover: "auto" });
    expect(body).toEqual({
      title: "Bear",
      author: "A",
      category: "",
      age: "4-7",
      language: "English",
      description: "Hi",
      tracks: [
        { id: "b", title: "Two", iconNum: 5, split: true },
        { id: "a", title: "", iconNum: null, split: null },
      ],
      splitChapters: true,
      normalise: false,
      coverDraft: null,
    });
  });

  it("sends a chosen cover source", () => {
    expect(coverDraftOf("generated")).toBe("generated");
    expect(coverDraftOf("none")).toBe("none");
    expect(coverDraftOf("auto")).toBeNull();
  });

  it("knows when a file has chapters", () => {
    expect(anyChapters([edit("a"), edit("b", { fileChapters: two })])).toBe(true);
    expect(anyChapters([edit("a")])).toBe(false);
  });
});

describe("upload errors", () => {
  it("names the file", () => {
    expect(uploadProblem("a.mp3", 415)).toBe("a.mp3 is not an audio file Lantern can read.");
    expect(uploadProblem("a.mp3", 415, "a.mp3 is not audio")).toBe("a.mp3 is not audio");
    expect(uploadProblem("big.m4b", 413)).toMatch(/^big\.m4b is too big/);
    expect(uploadProblem("a.mp3", 500, "Disk full")).toBe("a.mp3: Disk full");
    expect(uploadProblem("a.mp3", 0)).toMatch(/reach Lantern/);
  });

  it("explains a missing ffmpeg without the file", () => {
    expect(uploadProblem("a.mp3", 503)).toMatch(/ffmpeg/);
  });

  it("reads error and draft bodies safely", () => {
    expect(errorDetail({ detail: "No" })).toBe("No");
    expect(errorDetail({ detail: [{ msg: "x" }] })).toBe("");
    expect(errorDetail(null)).toBe("");
    expect(readDraftReply({ draftId: "d", tracks: [] })?.cover).toEqual({ available: false, source: null });
    expect(readDraftReply({ tracks: [] })).toBeNull();
  });
});

describe("a copy's starting state", () => {
  it("splits and gives icons as the original showed", () => {
    const [a, b] = withPrefill([edit("a"), edit("b")], {
      splitTracks: ["a"],
      trackIcons: [{ trackId: "b", iconId: "i1", iconUrl: "/i1" }],
      pieceIcons: [{ trackId: "a", start: 0, end: 1, iconId: "i2", iconUrl: "/i2" }],
    });
    expect(a.split).toBe(true);
    expect(Object.values(a.pieces ?? {})).toEqual([{ start: 0, end: 1, iconId: "i2", iconUrl: "/i2" }]);
    expect(b.split).toBeNull();
    expect(b.picture).toEqual({ id: "i1", url: "/i1" });
  });
});
