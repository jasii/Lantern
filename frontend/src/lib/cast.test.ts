import { describe, expect, it } from "vitest";
import { CAST_MODES, castModeOf, knownChosen, toggleDevice } from "./cast";

const devices = [
  { deviceId: "b", name: "Bedroom" },
  { deviceId: "k", name: "Kitchen" },
];

describe("casting choices", () => {
  it("offers off, chosen and any, in that order, with plain labels", () => {
    expect(CAST_MODES).toEqual([
      { value: "off", label: "Off" },
      { value: "chosen", label: "Only chosen devices" },
      { value: "any", label: "Any device" },
    ]);
  });

  it("treats a missing or unknown mode as off", () => {
    expect(castModeOf(undefined)).toBe("off");
    expect(castModeOf("everything")).toBe("off");
    expect(castModeOf("chosen")).toBe("chosen");
    expect(castModeOf("any")).toBe("any");
  });

  it("ticks and unticks a device without repeating it", () => {
    expect(toggleDevice(["b"], "k", true)).toEqual(["b", "k"]);
    expect(toggleDevice(["b", "k"], "k", true)).toEqual(["b", "k"]);
    expect(toggleDevice(["b", "k"], "b", false)).toEqual(["k"]);
  });

  it("sends only devices still on the family list, in the list's order", () => {
    expect(knownChosen(["k", "gone", "b"], devices)).toEqual(["b", "k"]);
    expect(knownChosen([], devices)).toEqual([]);
  });
});
