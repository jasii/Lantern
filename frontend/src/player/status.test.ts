import { describe, expect, it } from "vitest";
import { statusAfterPlayRejection } from "./status";

describe("statusAfterPlayRejection", () => {
  it.each(["NotAllowedError", "AbortError"])("%s leaves the player paused", (name) => {
    expect(statusAfterPlayRejection(new DOMException("blocked", name))).toBe("paused");
  });

  it.each([new DOMException("bad", "NotSupportedError"), new Error("x"), null, undefined])("%s is an error", (err) => {
    expect(statusAfterPlayRejection(err)).toBe("error");
  });
});
