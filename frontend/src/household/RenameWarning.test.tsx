import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { isNewName, RenameWarning } from "./RenameWarning";

describe("renaming", () => {
  it("warns only about a name that changes the sign-in", () => {
    expect(isNewName("Rowan", "Robin")).toBe(true);
    expect(isNewName("Rowan", " rowan ")).toBe(false);
    expect(isNewName("Rowan", "  ")).toBe(false);
  });

  it("says which name the apps need", () => {
    expect(renderToStaticMarkup(<RenameWarning of="family" />)).toContain("set up again with the new family name.");
    expect(renderToStaticMarkup(<RenameWarning of="child" />)).toContain("set up again with the new name.");
  });
});
