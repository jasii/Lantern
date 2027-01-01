import { describe, expect, it, vi } from "vitest";
import { editPiece, expandedByDefault, nameButtonText, pictureCounts, pieceIcon, pieceName, places, plannedByTrack, runNaming, showLabel, toName, unheardText, withPlanPictures } from "./cardPieces";
import { makeBody, mergeTracks, pieceKey, piecesToSend, type EditTrack, type PieceEdits } from "./cardsCreate";
import { planBody, readPlanReply, type Plan, type PlanPiece } from "./cardSplit";

const piece = (start: number, extra: Partial<PlanPiece> = {}): PlanPiece => ({ trackId: "a", title: `Part ${start}`, guess: `Part ${start}`, start, end: start + 1, unnamed: true, icon: null, ...extra });
const track = (extra: Partial<EditTrack> = {}): EditTrack => ({ id: "a", name: "a.mp3", duration: 60, guess: "a", title: "A", chapters: [], fileChapters: [], splitMarks: false, split: true, iconNum: null, ...extra });
const picture = { id: "p", url: "/p.png" };
const form = { title: "T", author: "", category: "", age: "", language: "", description: "" };
const options = { splitChapters: false, normalise: false, cover: "auto" as const };

describe("piece edits", () => {
  it("are keyed by whole milliseconds and removed when empty", () => {
    expect(pieceKey({ start: 1.2344, end: 2 })).toBe("1234-2000");
    let edits = editPiece(undefined, piece(0), { title: "Fox" });
    edits = editPiece(edits, piece(0), { icon: { iconNum: null, picture } });
    expect(edits["0-1000"]).toMatchObject({ title: "Fox", iconId: "p", iconUrl: "/p.png" });
    edits = editPiece(edits, piece(0), { icon: { iconNum: 4, picture: null } });
    expect(edits["0-1000"].iconNum).toBe(4);
    expect(edits["0-1000"].iconId).toBeUndefined();
    edits = editPiece(edits, piece(0), { title: "" });
    edits = editPiece(edits, piece(0), { icon: { iconNum: null, picture: null } });
    expect(edits).toEqual({});
  });

  it("go to the plan and the make request of a split file only", () => {
    const pieces = editPiece(undefined, piece(0), { title: " Fox " });
    const sent = [{ start: 0, end: 1, title: "Fox", iconNum: null, iconId: null }];
    expect(planBody([track({ pieces })], false, true)).toMatchObject({ tracks: [{ pieces: sent }], autoIcons: true });
    expect(makeBody(form, [track({ pieces })], options).tracks[0].pieces).toEqual(sent);
    expect(planBody([track({ pieces, split: false })], false).tracks[0]).not.toHaveProperty("pieces");
    expect(makeBody(form, [track({ pieces, split: null })], options).tracks[0]).not.toHaveProperty("pieces");
    // A whole track's chosen icon changes which pictures the pieces get.
    expect(planBody([track({ split: false, picture })], false, true).tracks[0]).toMatchObject({ iconId: "p" });
  });

  it("are cut to 500, keeping those of the current split", () => {
    const many: PieceEdits = Object.fromEntries(Array.from({ length: 501 }, (_, i) => [`${i * 1000}-${(i + 1) * 1000}`, { start: i, end: i + 1, title: "x" }]));
    const sent = piecesToSend(many, new Set(["500000-501000"]));
    expect(sent).toHaveLength(500);
    expect(sent[0].start).toBe(500);
  });

  it("stay when the server sends the list again", () => {
    const pieces = editPiece(undefined, piece(0), { title: "Fox" });
    const server = { id: "a", name: "a.mp3", duration: 60, title: "a", hasChapters: false, chapters: [] };
    expect(mergeTracks([track({ pieces })], [server])[0].pieces).toBe(pieces);
  });
});

describe("the plan", () => {
  it("fills in what an older server leaves out", () => {
    const old = { tracks: [{ trackId: "a", title: "One", start: 0, end: 1 }], total: 1 } as unknown as Plan;
    expect(readPlanReply(old)).toMatchObject({ tracks: [{ guess: "One", unnamed: false, icon: null }] });
  });

  it("numbers the tracks across the card", () => {
    const planned = plannedByTrack({ tracks: [piece(0), piece(1), piece(2), piece(0, { trackId: "b" })], total: 4 });
    const at = places([track(), track({ id: "b" }), track({ id: "c", split: false })], false, planned);
    expect(at.map((p) => [p.number, p.pieces?.length ?? 0])).toEqual([[1, 3], [4, 0], [5, 0]]);
  });

  it("opens short lists by default and keeps the person's choice", () => {
    expect(expandedByDefault(undefined, 30)).toBe(true);
    expect(expandedByDefault(undefined, 31)).toBe(false);
    expect(expandedByDefault(true, 31)).toBe(true);
    expect(showLabel(false, 8)).toBe("Show the 8 tracks");
    expect(showLabel(true, 8)).toBe("Hide the 8 tracks");
  });
});

describe("what a piece shows", () => {
  const matched = piece(0, { title: "Server", guess: "Guess", icon: picture });

  it("uses its own name, else the guess", () => {
    expect(pieceName(matched, undefined)).toBe("Guess");
    expect(pieceName(matched, { start: 0, end: 1, title: "Mine" })).toBe("Mine");
  });

  it("shows the chosen picture or number, the matched picture, else its place", () => {
    const at = { start: 0, end: 1 };
    expect(pieceIcon(matched, { ...at, iconUrl: "/own.png" }, 3, true).picture).toBe("/own.png");
    expect(pieceIcon(matched, { ...at, iconNum: 9 }, 3, true)).toEqual({ num: 9 });
    expect(pieceIcon(matched, undefined, 3, true).picture).toBe("/p.png");
    expect(pieceIcon(matched, undefined, 120, false)).toEqual({ picture: undefined, num: 100 });
  });

  it("counts pictures over the final tracks, using the plan's for a file that stays one", () => {
    const tracks = [track(), track({ id: "b" })];
    const planned = plannedByTrack({ tracks: [matched, piece(1), piece(0, { trackId: "b", icon: picture })], total: 3 });
    const shown = withPlanPictures(tracks, false, planned, new Map());
    expect(shown.get("b")).toEqual(picture);
    expect(pictureCounts(tracks, places(tracks, false, planned), shown)).toEqual({ found: 2, of: 3 });
  });
});

describe("naming from the audio", () => {
  const pieces = [piece(0), piece(1, { unnamed: false }), piece(2), piece(3), piece(4)];
  const list = toName(pieces.map((p, i) => ({ piece: p, number: 3 + i })), editPiece(undefined, pieces[2], { title: "Mine" }));

  it("asks only about unnamed pieces the person hasn't named", () => {
    expect(list.map((w) => w.number)).toEqual([3, 6, 7]);
    expect(nameButtonText(1)).toBe("Name 1 track with AI");
    expect(nameButtonText(5)).toBe("Name 5 tracks with AI");
    expect(unheardText(2)).toBe("No name could be heard for 2 tracks.");
    expect(unheardText(0)).toBe("");
  });

  const run = (ask: (p: PlanPiece) => Promise<{ title: string }>, controller = new AbortController(), named: (key: string) => boolean = () => false) => {
    const write = vi.fn();
    const progress = vi.fn();
    return { write, progress, done: runNaming(list, { signal: controller.signal, ask, named, write, progress }) };
  };

  it("writes each answer, counts the empty ones and leaves typed names alone", async () => {
    const typed = new Set<string>();
    const { write, done } = run(
      async (p) => {
        // The person types the last one while the first is being asked about.
        typed.add(pieceKey(pieces[4]));
        return { title: p.start === 0 ? "Fox" : "" };
      },
      new AbortController(),
      (key) => typed.has(key),
    );
    await expect(done).resolves.toEqual({ unheard: 1, problem: "" });
    expect(write.mock.calls).toEqual([[pieces[0], "Fox"]]);
  });

  it("stops at an error with what was done kept", async () => {
    const { write, done } = run(async (p) => {
      if (p.start) throw new Error("Busy");
      return { title: "Fox" };
    });
    await expect(done).resolves.toEqual({ unheard: 0, problem: "Busy" });
    expect(write).toHaveBeenCalledTimes(1);
  });

  it("drops an answer that comes back after it was stopped", async () => {
    const controller = new AbortController();
    const { write, progress, done } = run(async () => {
      controller.abort();
      return { title: "Fox" };
    }, controller);
    await done;
    expect(write).not.toHaveBeenCalled();
    expect(progress).toHaveBeenCalledTimes(1);
  });
});
