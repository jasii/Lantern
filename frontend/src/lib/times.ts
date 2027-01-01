/** Times typed by a person ("0:00 Intro", one per line) into split marks, and seconds back into "1:02:33". */

export interface TimeMark {
  title: string;
  /** Seconds. */
  start: number;
}

/** A line that had a time on it but could not be used. */
export interface OddLine {
  /** Counted from 1. */
  line: number;
  text: string;
  why: string;
}

/** "3:12", "1:02:33". */
export function clockText(seconds: number): string {
  const total = Math.max(0, Math.floor(seconds || 0));
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = String(total % 60).padStart(2, "0");
  return h ? `${h}:${String(m).padStart(2, "0")}:${s}` : `${m}:${s}`;
}

// Anything shaped like a time; whether it is one is checked afterwards.
const SHAPE = /(?<![\d:])\d+(?::\d+)+(?:\.\d+)?(?![\d:])/;
const TIME = /^(?:(\d{1,2}):([0-5]\d):([0-5]\d)|(\d{1,3}):([0-5]\d))(?:\.\d+)?$/;
/** The bullet or "1." a pasted list starts its lines with. */
const BULLET = /^(?:[-–—*•·‣▪◦+>]+|\d{1,3}[.)](?=\s))\s*/;
const EDGES = /^(?:[\s\-–—:|.,;=~•·*]|\(\s*\)|\[\s*\])+|(?:[\s\-–—:|,;=~•·*]|\(\s*\)|\[\s*\])+$/g;

const seconds = (time: string): number | null => {
  const m = TIME.exec(time);
  if (!m) return null;
  return m[1] !== undefined ? +m[1] * 3600 + +m[2] * 60 + +m[3] : +m[4] * 60 + +m[5];
};

/**
 * One mark per line with a time (before or after the title); lines without one are left out. The marks come back in
 * time order. `duration` (when known) rejects times past the end of the file.
 */
export function parseTimes(text: string, duration = 0): { marks: TimeMark[]; odd: OddLine[] } {
  const found: (TimeMark & { line: number; text: string })[] = [];
  const odd: OddLine[] = [];
  text.split(/\r?\n/).forEach((raw, i) => {
    const line = raw.trim().replace(BULLET, "");
    const time = SHAPE.exec(line);
    if (!time) return;
    const bad = (why: string) => odd.push({ line: i + 1, text: raw.trim(), why });
    const start = seconds(time[0]);
    if (start === null) return bad("not a time");
    if (duration > 0 && start >= duration) return bad("past the end");
    let before = line.slice(0, time.index);
    let rest = line.slice(time.index + time[0].length);
    // "(3:20)" and "[7:10]": the brackets go with the time.
    if (/[([]\s*$/.test(before) && /^\s*[)\]]/.test(rest)) {
      before = before.replace(/[([]\s*$/, "");
      rest = rest.replace(/^\s*[)\]]/, "");
    }
    // "0:00 - 3:20 Name": the second time of a range is not part of the name.
    rest = rest.replace(/^\s*[-–—]\s*\d+(?::\d+)+(?:\.\d+)?/, "");
    const title = `${before.replace(EDGES, "")} ${rest.replace(EDGES, "")}`.trim();
    found.push({ title: title.slice(0, 200), start, line: i + 1, text: raw.trim() });
  });
  found.sort((a, b) => a.start - b.start || a.line - b.line);
  const marks: TimeMark[] = [];
  for (const f of found) {
    if (marks.length && f.start - marks[marks.length - 1].start < 1) odd.push({ line: f.line, text: f.text, why: "same time as another line" });
    else marks.push({ title: f.title, start: f.start });
  }
  odd.sort((a, b) => a.line - b.line);
  return { marks, odd };
}

/** The pieces the server will keep for these marks: the first starts at 0, with an "Intro" added when there is a gap. */
export function pieces(marks: readonly TimeMark[]): TimeMark[] {
  if (!marks.length) return [];
  const [first, ...rest] = marks;
  const all = first.start > 1 ? [{ title: "Intro", start: 0 }, first, ...rest] : [{ ...first, start: 0 }, ...rest];
  return all.map((m, i) => ({ title: m.title.trim() || `Part ${i + 1}`, start: m.start }));
}

/** Marks as the lines a person would type. */
export const timesText = (marks: readonly TimeMark[]) => marks.map((m) => `${clockText(m.start)} ${m.title}`.trim()).join("\n");

/** Where one section of a track ends and the next begins, as fractions of the whole. Boundaries closer than `min` to each other or to an end are left out. */
export function sectionCuts(list: readonly TimeMark[], duration: number, min = 0.02): number[] {
  const cuts: number[] = [];
  if (duration <= 0) return cuts;
  for (const mark of list.slice(1)) {
    const at = mark.start / duration;
    if (at - (cuts[cuts.length - 1] ?? 0) >= min && 1 - at >= min) cuts.push(at);
  }
  return cuts;
}

/** Which section is at this many seconds: the last to have started, the first before that, -1 with no sections. */
export function sectionAt(list: readonly TimeMark[], seconds: number): number {
  let found = list.length ? 0 : -1;
  // A seek to a start can land a hair short of it.
  list.forEach((mark, i) => {
    if (mark.start <= seconds + 0.05) found = i;
  });
  return found;
}
