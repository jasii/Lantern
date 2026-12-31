import { describe, expect, it } from "vitest";
import { chosenPasswordProblem, passwordProblem } from "./password";

describe("chosenPasswordProblem", () => {
  it("accepts a password that follows the rule", () => {
    expect(chosenPasswordProblem("Quiet-harbour", "Emma")).toBe("");
  });
  it("names everything that is missing", () => {
    expect(chosenPasswordProblem("abc", "Emma")).toBe("The password needs at least 8 characters, a capital letter and a special character such as ! or ?.");
    expect(chosenPasswordProblem("QUIET-HARBOUR", "Emma")).toBe("The password needs a lower-case letter.");
    expect(chosenPasswordProblem("QuietHarbour7", "Emma")).toBe("The password needs a special character such as ! or ?.");
  });
  it("does not take a space or an accented letter for a special character", () => {
    expect(chosenPasswordProblem("Quiet Harbour", "Emma")).toMatch(/special character/);
    expect(chosenPasswordProblem("QuietHarbo\u0301ur", "Emma")).toMatch(/special character/);
  });
  it("refuses the person's name, however it is written", () => {
    expect(chosenPasswordProblem("Hi-eMMa-77", "Emma")).toMatch(/name used to sign in/);
    expect(chosenPasswordProblem("Em-ma-Quiet", "Emma")).toMatch(/name used to sign in/);
    expect(chosenPasswordProblem("Quiet-smith", "Emma Smith")).toMatch(/name used to sign in/);
  });
  it("lets very short names pass, they are part of ordinary words", () => {
    expect(chosenPasswordProblem("Quiet-boats", "Bo")).toBe("");
  });
  it("says which password it is about", () => {
    expect(chosenPasswordProblem("Quiet7-", "Emma", "The app password")).toBe("The app password needs at least 8 characters.");
  });
});

describe("passwordProblem", () => {
  it("accepts a different, good, repeated password", () => {
    expect(passwordProblem("old-password", "Quiet-harbour", "Quiet-harbour", "Emma")).toBe("");
  });
  it("asks for the current password", () => {
    expect(passwordProblem("", "Quiet-harbour", "Quiet-harbour", "Emma")).toMatch(/current password/);
  });
  it("refuses a password that breaks the rule", () => {
    expect(passwordProblem("old-password", "short", "short", "Emma")).toMatch(/new password needs at least 8/);
  });
  it("refuses the same password", () => {
    expect(passwordProblem("Quiet-harbour", "Quiet-harbour", "Quiet-harbour", "Emma")).toMatch(/different/);
  });
  it("refuses a repeat that does not match", () => {
    expect(passwordProblem("old-password", "Quiet-harbour", "Quiet-harbor", "Emma")).toMatch(/don't match/);
  });
});
