import { describe, expect, it } from "vitest";
import { cardIconsUrl, iconHint, matchesOf, PICTURES_HINT, picturesHint, shownMatches, wantsPicture } from "./cardIcons";
import { makeBody, type EditTrack } from "./cardsCreate";

const track = (id: string, extra: Partial<EditTrack> = {}): EditTrack => ({ id, name: `${id}.mp3`, duration: 60, guess: `Guess ${id}`, title: `Title ${id}`, chapters: [], fileChapters: [], splitMarks: false, split: null, iconNum: null, ...extra });
const picture = { id: "a".repeat(32), url: "/api/icons/a.png" };

describe("matching by name", () => {
  it("asks about whole tracks with no chosen icon, by the title as shown", () => {
    const tracks = [track("a"), track("b", { title: " " }), track("c", { iconNum: 3 }), track("d", { picture }), track("e", { split: true })];
    expect(wantsPicture(tracks, false)).toEqual([{ id: "a", title: "Title a" }, { id: "b", title: "Guess b" }]);
  });

  it("shows a picture only while the title is the one asked about", () => {
    const matches = matchesOf([{ id: "a", title: "Dragon" }, { id: "b", title: "Fox" }], [picture, null]);
    expect([...shownMatches([{ id: "a", title: "Dragon" }, { id: "b", title: "Fox" }], matches).keys()]).toEqual(["a"]);
    expect(shownMatches([{ id: "a", title: "Dragons at night" }], matches).size).toBe(0);
  });

  it("says how many were found", () => {
    expect(picturesHint({ on: false, ready: false, found: 0, of: 12 })).toBe(PICTURES_HINT);
    expect(picturesHint({ on: true, ready: false, found: 0, of: 12 })).toBe(PICTURES_HINT);
    expect(picturesHint({ on: true, ready: true, found: 7, of: 12 })).toBe("Pictures for 7 of 12 tracks");
    expect(picturesHint({ on: true, ready: true, found: 0, of: 12 })).toBe("No pictures match these names");
  });

  it("says where a track's icon comes from", () => {
    expect(iconHint(track("a"), false)).toBe("Follows its place");
    expect(iconHint(track("a", { iconNum: 7 }), false)).toBe("Number 7");
    expect(iconHint(track("a"), true)).toBe("From its name");
    expect(iconHint(track("a", { picture }), true)).toBe("Chosen picture");
  });

  it("builds the search address", () => {
    expect(cardIconsUrl(" a fox ", 2)).toBe("/api/admin/cards/icons?q=a%20fox&page=2&page_size=60");
  });
});

describe("the make request", () => {
  const form = { title: "T", author: "", category: "", age: "", language: "", description: "" };
  const options = { splitChapters: false, normalise: false, cover: "auto" as const };

  it("sends the chosen picture and the switch only when set", () => {
    const off = makeBody(form, [track("a")], { ...options, autoIcons: false });
    expect("autoIcons" in off).toBe(false);
    expect("iconId" in off.tracks[0]).toBe(false);
    const on = makeBody(form, [track("a", { picture })], { ...options, autoIcons: true });
    expect(on.autoIcons).toBe(true);
    expect(on.tracks[0]).toMatchObject({ iconId: picture.id, iconNum: null });
  });
});
