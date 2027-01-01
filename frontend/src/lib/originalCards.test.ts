import { describe, expect, it } from "vitest";
import { cardLink, linkFromRecords, looksLikeCardLink, scanProblem, startProblem, startOutcome } from "./originalCards";

const data = (text: string) => new DataView(new TextEncoder().encode(text).buffer);

describe("card links", () => {
  it.each([
    "https://yoto.io/aB3_-?sig=abc",
    "https://www.yoto.io/Ab123?s=1",
    "HTTPS://YOTO.IO/Ab123?s=1",
    "https://share.yoto.co/p/Ab123?sig=abc&x=1#frag",
    "https://www.share.yoto.co/p/Ab123?sig=abc",
  ])("accepts %s", (link) => {
    expect(looksLikeCardLink(link)).toBe(true);
  });

  it.each([
    "",
    "Ab123",
    "https://yoto.io/Ab123",
    "https://yoto.io/Ab123?",
    "https://yoto.io/Ab123#x?s=1",
    "http://yoto.io/Ab123?s=1",
    "https://yoto.io:443/Ab123?s=1",
    "https://me@yoto.io/Ab123?s=1",
    "https://yoto.io.example.com/Ab123?s=1",
    "https://yoto.io/Ab1234?s=1",
    "https://yoto.io/p/Ab123?s=1",
    "https://share.yoto.co/Ab123?s=1",
    "https://yoto.io/Ab123/?s=1",
    "https://yoto.io/Ab123?s=1 and more",
    `https://yoto.io/Ab123?${"a".repeat(3000)}`,
  ])("refuses %s", (link) => {
    expect(looksLikeCardLink(link)).toBe(false);
  });

  it("trims pasted text and adds a missing https://", () => {
    expect(cardLink("  yoto.io/Ab123?s=1\n")).toBe("https://yoto.io/Ab123?s=1");
    expect(cardLink(" https://yoto.io/Ab123?s=A%2Fb ")).toBe("https://yoto.io/Ab123?s=A%2Fb");
  });
});

describe("tag records", () => {
  it("takes the first web address that is a card link", () => {
    const records = [
      { recordType: "text", data: data("https://yoto.io/Text1?s=1") },
      { recordType: "url", data: data("https://example.com/") },
      { recordType: "empty", data: null },
      { recordType: "absolute-url", data: data("https://yoto.io/Ab123?s=1") },
      { recordType: "url", data: data("https://yoto.io/Later?s=1") },
    ];
    expect(linkFromRecords(records)).toBe("https://yoto.io/Ab123?s=1");
    expect(linkFromRecords(records.slice(0, 3))).toBeNull();
  });
});

describe("problem wording", () => {
  it("says what happened", () => {
    expect(startProblem(404)).toBe("Your Lantern server needs an update before it can add original cards.");
    expect(startProblem(405, "Method Not Allowed")).toBe(startProblem(404));
    expect(startProblem(409, "Another one is running.")).toBe("Another one is running.");
    expect(startProblem(400, "Not a card link.")).toBe("Not a card link.");
    expect(startProblem(0)).toMatch(/reach/);
    expect(scanProblem("NotAllowedError")).toMatch(/allowed/);
    expect(scanProblem("NotReadableError")).toMatch(/turned on/);
    expect(scanProblem("NotSupportedError")).toMatch(/can't scan/);
  });
});

describe("startOutcome", () => {
  it("tells a job, a book in the library and a waiting card apart", () => {
    expect(startOutcome({ jobId: "j", cardId: "c" })).toEqual({ jobId: "j" });
    expect(startOutcome({ exists: true, cardId: "c", slug: "s", title: "T" })).toEqual({ slug: "s", title: "T" });
    expect(startOutcome({ exists: false, cardId: "c", status: "waiting", submissionId: "x" })).toEqual({ waiting: true });
  });
});
