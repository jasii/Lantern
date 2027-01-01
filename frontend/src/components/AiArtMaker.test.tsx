import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { AiArtView } from "./AiArtMaker";
import { keyHint } from "../admin/system/ImageSettings";
import { applyCardArt, applyCollectionArt, generateCardArt, generateCollectionArt } from "../lib/artApi";
import { sendJson } from "../lib/api";

vi.mock("../lib/api", () => ({ api: vi.fn(), getJson: vi.fn(), sendJson: vi.fn(async () => ({})) }));

const noop = () => {};
const view = (over: Partial<Parameters<typeof AiArtView>[0]> = {}) =>
  renderToStaticMarkup(<AiArtView what="card" preview={null} working={false} extra="" error="" onExtra={noop} onGenerate={noop} onUse={noop} onCancel={noop} {...over} />);

describe("AiArtView", () => {
  it("offers Make picture before anything exists", () => {
    const html = view();
    expect(html).toContain("Make picture");
    expect(html).not.toContain("Use this picture");
  });

  it("shows progress and locks buttons while working", () => {
    const html = view({ working: true });
    expect(html).toContain("Making a picture");
    expect(html).toContain("disabled");
    expect(html).toContain("Cancel");
  });

  it("shows the preview with Try again and Use this picture", () => {
    const html = view({ preview: { previewId: "p1", url: "/api/admin/art-previews/p1.jpg" } });
    expect(html).toContain("/api/admin/art-previews/p1.jpg");
    expect(html).toContain("Try again");
    expect(html).toContain("Use this picture");
  });

  it("disables Cancel while the chosen picture is being saved", () => {
    const html = view({ preview: { previewId: "p", url: "/x.jpg" }, working: true, applying: true });
    expect(html).toMatch(/<button[^>]*disabled[^>]*>Cancel/);
    expect(view({ working: true })).not.toMatch(/<button[^>]*disabled[^>]*>Cancel/);
  });

  it("shows an error", () => {
    expect(view({ error: "Busy, try later" })).toContain("Busy, try later");
  });
});

describe("art api", () => {
  it("sends the trimmed extra words only when there are some", async () => {
    await generateCardArt("a b", "  a red scarf ");
    expect(sendJson).toHaveBeenLastCalledWith("/api/admin/cards/a%20b/art/generate", "POST", { extra: "a red scarf" });
    await generateCollectionArt("k", "");
    expect(sendJson).toHaveBeenLastCalledWith("/api/admin/collections/k/art/generate", "POST", {});
  });

  it("applies a preview by id", async () => {
    await applyCardArt("s", "p1");
    expect(sendJson).toHaveBeenLastCalledWith("/api/admin/cards/s/art/apply", "POST", { previewId: "p1" });
    await applyCollectionArt("k", "p2");
    expect(sendJson).toHaveBeenLastCalledWith("/api/admin/collections/k/art/apply", "POST", { previewId: "p2" });
  });
});

describe("keyHint", () => {
  const base = { provider: "openai", has_key: false, key_last4: "", uses_text_key: false } as Parameters<typeof keyHint>[0];
  it("shows the last four digits of a saved key", () => {
    expect(keyHint({ ...base!, has_key: true, key_last4: "ab12" }, "openai")).toBe("Saved, ends in ab12");
  });
  it("says when the text key is shared", () => {
    expect(keyHint({ ...base!, uses_text_key: true }, "openai")).toContain("same key");
  });
  it("asks for a key otherwise", () => {
    expect(keyHint(base, "gemini")).toBe("Paste API key");
  });
});
