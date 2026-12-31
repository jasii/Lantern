import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { SWATCHES } from "./ColorPicker";
import { LookFields } from "./LookFields";

const draw = (color: string, avatar = "") =>
  renderToStaticMarkup(<LookFields name="Mia" avatar={avatar} onAvatar={() => {}} color={color} onColor={() => {}} photoUrl={null} />);

describe("LookFields", () => {
  it("marks the chosen colour, whatever its capitals", () => {
    const [name, hex] = SWATCHES[5];
    expect(draw(hex.toUpperCase())).toMatch(new RegExp(`aria-label="${name}"[^>]*aria-pressed="true"`));
  });

  it("shows any other colour as the custom one", () => {
    const html = draw("#123456");
    expect(html).toContain("Custom color, chosen");
    expect(html).not.toContain('aria-pressed="true"');
  });

  it("offers the automatic colour only once another is chosen", () => {
    expect(draw("")).toContain("Picked automatically");
    expect(draw("#123456")).toContain("Use the automatic color");
  });

  it("draws three emoji smaller, so they fit the circle", () => {
    expect(draw("", "🦊🐻🐼")).toContain('<span class="glyphs glyphs-3">🦊🐻🐼</span>');
  });
});
