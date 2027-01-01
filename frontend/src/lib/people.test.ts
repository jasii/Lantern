import { describe, expect, it } from "vitest";
import { familyPrompt, familyText } from "./people";
import { signInFailureText } from "./profiles";

describe("familyPrompt", () => {
  it("reads the family_required answer", () => {
    expect(familyPrompt(409, { code: "family_required", message: "Enter your family name too." })).toEqual({
      code: "family_required",
      message: "Enter your family name too.",
    });
  });
  it("reads family_ambiguous and falls back to its own words", () => {
    expect(familyPrompt(409, { code: "family_ambiguous" })).toEqual({
      code: "family_ambiguous",
      message: "Ask your server admin for help signing in.",
    });
  });
  it("ignores other answers", () => {
    expect(familyPrompt(401, { code: "family_required" })).toBeNull();
    expect(familyPrompt(409, "Someone in this family already uses that name")).toBeNull();
    expect(familyPrompt(409, { code: "other" })).toBeNull();
    expect(familyPrompt(409, undefined)).toBeNull();
  });
});

describe("familyText", () => {
  it("joins family names and copes with none", () => {
    expect(familyText(["Smith", "Jones"])).toBe("Smith, Jones");
    expect(familyText([])).toBe("");
    expect(familyText(undefined)).toBe("");
  });
});

describe("signInFailureText with an object detail", () => {
  it("never prints an object", () => {
    expect(signInFailureText(409, { code: "x" }, null)).toBe("Couldn't sign in. Try again.");
    expect(signInFailureText(409, { code: "x", message: "Hi" }, null)).toBe("Hi");
    expect(signInFailureText(401, { code: "x" }, null)).toBe("Invalid username or password");
  });
});
