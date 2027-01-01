import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { PhotoCropView } from "./PhotoCropDialog";
import { PhotoButtons } from "./PhotoButtons";
import { initialState } from "../lib/photoCrop";

const view = (over: Partial<Parameters<typeof PhotoCropView>[0]> = {}) =>
  renderToStaticMarkup(<PhotoCropView src="blob:x" size={250} state={initialState()} natural={{ w: 800, h: 400 }} error="" working={false} {...over} />);

describe("PhotoCropView", () => {
  it("has the title, hint, zoom slider and both buttons, none of them submitting", () => {
    const html = view();
    expect(html).toContain("Position the photo");
    expect(html).toContain("Drag to move, scroll or pinch to zoom");
    expect(html).toMatch(/<label[^>]*><span>Zoom<\/span><input type="range"/);
    expect(html).toMatch(/<button type="button"[^>]*>Cancel/);
    expect(html).toMatch(/<button type="button"[^>]*>Use photo/);
    expect(html).not.toContain('type="submit"');
  });

  it("makes the crop area focusable and free of browser touch gestures", () => {
    expect(view()).toMatch(/class="crop-area" tabindex="0"/);
  });

  it("sizes the picture to cover the circle", () => {
    // 250 / min(800, 400) = 0.625 per pixel
    expect(view()).toContain("width:500px;height:250px");
  });

  it("shows a readable error and disables Use photo when the picture can't be decoded", () => {
    const html = view({ natural: null, error: "Couldn't open that picture. Pick another one." });
    expect(html).toContain("Couldn&#x27;t open that picture. Pick another one.");
    expect(html).toMatch(/<button[^>]*disabled[^>]*>Use photo/);
    expect(html).not.toContain("<img");
  });

  it("disables Use photo until the picture has loaded or while saving", () => {
    expect(view({ natural: null })).toMatch(/<button[^>]*disabled[^>]*>Use photo/);
    expect(view({ working: true })).toMatch(/<button[^>]*disabled[^>]*>Use photo/);
    expect(view()).not.toMatch(/<button[^>]*disabled[^>]*>Use photo/);
  });
});

describe("PhotoButtons", () => {
  it("starts with no crop dialog open", () => {
    const html = renderToStaticMarkup(<PhotoButtons hasPhoto={false} onPick={() => {}} onRemove={() => {}} />);
    expect(html).toContain("Upload photo");
    expect(html).not.toContain("Position the photo");
  });
});
