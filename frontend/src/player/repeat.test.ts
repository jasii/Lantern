import { describe, expect, it } from "vitest";
import { afterTrackEnd, nextRepeat, repeatDescription, repeatLabel, showRepeatButton } from "./repeat";

describe("repeat button", () => {
  it("cycles off, card, track, off", () => {
    expect(nextRepeat("off")).toBe("card");
    expect(nextRepeat("card")).toBe("track");
    expect(nextRepeat("track")).toBe("off");
  });

  it("has its own words for each state", () => {
    expect(repeatLabel("off")).toBe("Repeat off");
    expect(repeatLabel("card")).toBe("Repeating card");
    expect(repeatLabel("track")).toBe("Repeating track");
    expect(new Set((["off", "card", "track"] as const).map(repeatDescription)).size).toBe(3);
  });

  it("shows for the layout, or while repeat is on", () => {
    expect(showRepeatButton(true, "off")).toBe(true);
    expect(showRepeatButton(false, "off")).toBe(false);
    expect(showRepeatButton(false, "card")).toBe(true);
    expect(showRepeatButton(false, "track")).toBe(true);
  });
});

describe("afterTrackEnd", () => {
  it("off moves on, and finishes after the last track", () => {
    expect(afterTrackEnd("off", 0, 3)).toEqual({ kind: "play", index: 1 });
    expect(afterTrackEnd("off", 2, 3)).toEqual({ kind: "finish" });
    expect(afterTrackEnd("off", 0, 1)).toEqual({ kind: "finish" });
  });

  it("track plays the same track again", () => {
    expect(afterTrackEnd("track", 1, 3)).toEqual({ kind: "play", index: 1 });
    expect(afterTrackEnd("track", 0, 1)).toEqual({ kind: "play", index: 0 });
  });

  it("card moves on and wraps to the first track", () => {
    expect(afterTrackEnd("card", 0, 3)).toEqual({ kind: "play", index: 1 });
    expect(afterTrackEnd("card", 2, 3)).toEqual({ kind: "play", index: 0 });
    expect(afterTrackEnd("card", 0, 1)).toEqual({ kind: "play", index: 0 });
  });

  it("an end-of-story sleep timer wins over repeat, without finishing the card", () => {
    expect(afterTrackEnd("track", 1, 3, true)).toEqual({ kind: "stop" });
    expect(afterTrackEnd("card", 2, 3, true)).toEqual({ kind: "stop" });
    expect(afterTrackEnd("card", 0, 3, true)).toEqual({ kind: "play", index: 1 });
    expect(afterTrackEnd("off", 2, 3, true)).toEqual({ kind: "finish" });
    expect(afterTrackEnd("off", 0, 3, true)).toEqual({ kind: "play", index: 1 });
  });
});
