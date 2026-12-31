import { describe, expect, it } from "vitest";
import { arrange, filesInOrder, moveTo, placeText, refsOf, rowsOf, step, unitsOf, type Output } from "./cardOrder";
import { makeBody, type EditTrack } from "./cardsCreate";
import { planBody, type PlanPiece } from "./cardSplit";

const out = (key: string, trackId: string, start = 0, whole = false): Output => ({ key, trackId, start, end: start + 1, whole, piece: whole ? null : ({ trackId, start, end: start + 1 } as PlanPiece) });
const [A, b1, b2, b3, C] = [out("A", "a", 0, true), out("b1", "b", 0), out("b2", "b", 1), out("b3", "b", 2), out("C", "c", 0, true)];
const list = [A, b1, b2, b3, C];
const ref = (o: Output) => ({ trackId: o.trackId, start: o.start, end: o.end });
const keys = (l: Output[]) => l.map((o) => o.key).join(" ");
const by = (order: Parameters<typeof arrange>[1]) => keys(arrange(list, order));
const open = () => true;
const shut = () => false;

describe("arrange", () => {
  it("follows the order, and puts the rest after their neighbours", () => {
    expect(by(null)).toBe("A b1 b2 b3 C");
    expect(by([])).toBe("A b1 b2 b3 C");
    expect(by([b2, A, b1, b3, C].map(ref))).toBe("b2 A b1 b3 C");
    expect(by([C, b3].map(ref))).toBe("A b1 b2 C b3");
    expect(by([ref(C), { trackId: "b", start: 7, end: 9 }, ref(A)])).toBe("C A b1 b2 b3");
    expect(by([ref(C), ref(C), { trackId: "x", start: 0, end: 1 }, ref(A)])).toBe("C A b1 b2 b3");
  });

  it("matches a whole file by its id and a cut within 0.05 s", () => {
    expect(by([{ trackId: "c", start: 5, end: 9 }, { trackId: "b", start: 2.04, end: 2.96 }])).toBe("A b1 b2 C b3");
  });

  it("orders the files by their first tracks", () => {
    const files = ["a", "b", "c"].map((id) => ({ id, duration: 1 }) as EditTrack);
    expect(filesInOrder(files, [C, b2, A, b1].map(ref)).map((f) => f.id)).toEqual(["c", "b", "a"]);
  });

  it("is sent with the plan and the card only while something is split", () => {
    const track = { id: "b", title: "", split: true, iconNum: null, chapters: [] } as unknown as EditTrack;
    const order = [ref(b2), ref(b1)];
    const form = { title: "T", author: "", category: "", age: "", language: "", description: "" };
    const options = { splitChapters: false, normalise: false, cover: "auto" as const, order };
    expect(planBody([track], false, false, new Set(), order)).toMatchObject({ order });
    expect(makeBody(form, [track], options).order).toEqual(order);
    expect(planBody([{ ...track, split: false }], false, false, new Set(), order)).not.toHaveProperty("order");
    expect(makeBody(form, [{ ...track, split: false }], options)).not.toHaveProperty("order");
  });
});

describe("rows", () => {
  const said = (l: Output[], isOpen: () => boolean = open) => rowsOf(l, isOpen).map((r) => r.key).join(" ");

  it("heads each run, and puts the naming once", () => {
    expect(said(list)).toBe("A h:b1 n:b b1 b2 b3 C");
    expect(said(list, shut)).toBe("A h:b1 n:b C");
    expect(said([b1, b2, A, b3, C])).toBe("h:b1 n:b b1 b2 A b3 C");
    // A lone piece first: the naming still goes under the header.
    expect(said([b3, A, b1, b2])).toBe("b3 A h:b1 n:b b1 b2");
    expect(said([b1, A, b2, C, b3])).toBe("b1 n:b A b2 C b3");
  });

  it("numbers the tracks and counts the file's whole split", () => {
    const rows = rowsOf([b1, b2, A, b3], shut);
    expect(rows[0]).toMatchObject({ number: 1, of: 3 });
    expect(rows[3]).toMatchObject({ key: "b3", number: 4, inRun: false });
  });
});

describe("moving", () => {
  it("passes a closed group as one, and a header's run past whole runs", () => {
    expect(step(unitsOf(list, "track", shut), "A", 1)).toEqual(["b1", "b2", "b3", "A", "C"]);
    expect(step(unitsOf(list, "track", open), "A", 1)).toEqual(["b1", "A", "b2", "b3", "C"]);
    expect(step(unitsOf(list, "run", open), "b1", 1)).toEqual(["A", "C", "b1", "b2", "b3"]);
    expect(step(unitsOf(list, "track", open), "A", -1)).toBeNull();
    expect(step(unitsOf(list, "track", open), "C", 1)).toBeNull();
  });

  it("drops before or after another row", () => {
    const units = unitsOf(list, "track", open);
    expect(moveTo(units, "C", "b2", false)).toEqual(["A", "b1", "C", "b2", "b3"]);
    expect(moveTo(units, "b1", "C", true)).toEqual(["A", "b2", "b3", "C", "b1"]);
    expect(moveTo(units, "b1", "b1", true)).toBeNull();
    expect(moveTo(units, "b1", "A", true)).toBeNull();
  });

  it("keeps the refs and says the new place", () => {
    expect(refsOf(list, ["C", "b2"])).toEqual([ref(C), ref(b2)]);
    expect(placeText(["A", "b1", "C"], ["C"])).toBe("Track 3 of 3");
    expect(placeText(["A", "b1", "b2"], ["b1", "b2"])).toBe("Tracks 2 to 3 of 3");
  });
});
