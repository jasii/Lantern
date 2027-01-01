import { describe, expect, it } from "vitest";
import { clockText, parseTimes, pieces, sectionAt, sectionCuts, timesText } from "./times";

const marks = (text: string, duration?: number) => parseTimes(text, duration).marks;

describe("parseTimes", () => {
  it("reads mm:ss and h:mm:ss", () => {
    expect(marks("0:00 Intro\n1:02:33 Chapter two")).toEqual([{ title: "Intro", start: 0 }, { title: "Chapter two", start: 3753 }]);
    expect(marks("75:00 Late")).toEqual([{ title: "Late", start: 4500 }]);
  });

  it("takes the time before or after the text, with bullets, dashes and brackets", () => {
    expect(marks("- 0:00 - Intro\n• The bear (3:20)\n3. Home – 5:00\n[07:10] Bed\n* 8:00 | Night")).toEqual([
      { title: "Intro", start: 0 },
      { title: "The bear", start: 200 },
      { title: "Home", start: 300 },
      { title: "Bed", start: 430 },
      { title: "Night", start: 480 },
    ]);
  });

  it("keeps numbers that belong to the name, and drops the end of a range", () => {
    expect(marks("0:00 101 Dalmatians")[0].title).toBe("101 Dalmatians");
    expect(marks("0:00 - 3:20 Intro")).toEqual([{ title: "Intro", start: 0 }]);
    expect(marks("2:00")).toEqual([{ title: "", start: 120 }]);
  });

  it("ignores lines without a time and sorts by time", () => {
    const read = parseTimes("Chapters\n\n5:00 B\nby someone\n0:00 A");
    expect(read.marks.map((m) => m.title)).toEqual(["A", "B"]);
    expect(read.odd).toEqual([]);
  });

  it("says which lines are odd", () => {
    const read = parseTimes("0:00 A\n1:75 B\n9:00 C\n0:00 D\n1:2:3:4 E", 300);
    expect(read.marks.map((m) => m.title)).toEqual(["A"]);
    expect(read.odd.map((o) => [o.line, o.why])).toEqual([
      [2, "not a time"],
      [3, "past the end"],
      [4, "same time as another line"],
      [5, "not a time"],
    ]);
  });
});

describe("pieces", () => {
  it("starts at 0, adding an Intro when there is a gap", () => {
    expect(pieces([{ title: "A", start: 1 }, { title: "", start: 60 }])).toEqual([{ title: "A", start: 0 }, { title: "Part 2", start: 60 }]);
    expect(pieces([{ title: "A", start: 10 }])).toEqual([{ title: "Intro", start: 0 }, { title: "A", start: 10 }]);
    expect(pieces([])).toEqual([]);
  });
});

describe("clock", () => {
  it("writes times that read back", () => {
    expect(clockText(0)).toBe("0:00");
    expect(clockText(192.7)).toBe("3:12");
    expect(clockText(3753)).toBe("1:02:33");
    const list = [{ title: "Intro", start: 0 }, { title: "Two", start: 3753 }];
    expect(marks(timesText(list))).toEqual(list);
  });
});

describe("sections", () => {
  const list = [0, 25, 26, 50, 99].map((start) => ({ title: `At ${start}`, start }));

  it("cuts between sections, dropping crowded ones", () => {
    expect(sectionCuts(list, 100)).toEqual([0.25, 0.5]);
    expect(sectionCuts(list, 100, 0)).toEqual([0.25, 0.26, 0.5, 0.99]);
    expect(sectionCuts(list, 0)).toEqual([]);
    expect(sectionCuts([], 100)).toEqual([]);
  });

  it("finds the section at a time", () => {
    expect(sectionAt(list, 0)).toBe(0);
    expect(sectionAt(list, 30)).toBe(2);
    expect(sectionAt(list, 49.96)).toBe(3);
    expect(sectionAt(list, 49.9)).toBe(2);
    expect(sectionAt([{ title: "Late", start: 10 }], 2)).toBe(0);
    expect(sectionAt([], 5)).toBe(-1);
  });
});
