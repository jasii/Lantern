import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { CoverOptions } from "../cards/CoverSheet";
import { aiFor, pictureModelNote, savedText, textModelNote, type AiStatus } from "../lib/ai";
import { AiButton, AiContext, AiSetupLink } from "./Ai";
import { AiArtMaker } from "./AiArtMaker";

const nothing = () => {};
const off = { ready: false, problem: "", setup: "pictures" as const };
const status = (pictures: Partial<AiStatus["pictures"]> = {}): AiStatus => ({
  text: { ready: true, problem: "", setup: "text" },
  naming: { ready: true, problem: "", setup: "text" },
  pictures: { ...off, ...pictures },
});
const button = (admin: boolean, now: AiStatus | null | "unknown") =>
  renderToStaticMarkup(
    <AiContext.Provider value={{ admin, status: now, reload: nothing }}>
      <AiButton feature="pictures" onClick={nothing}>Draw</AiButton>
    </AiContext.Provider>,
  );

describe("AiButton", () => {
  it("is not there for anyone but the server admin", () => {
    expect(button(false, status({ ready: true }))).toBe("");
    expect(renderToStaticMarkup(<AiButton feature="text" onClick={nothing}>Ask</AiButton>)).toBe("");
    expect(renderToStaticMarkup(<AiArtMaker what="card" generate={async () => ({ previewId: "", url: "" })} apply={async () => {}} />)).toBe("");
  });

  it("is grayed out with a link to the right settings until it is set up", () => {
    const html = button(true, status());
    expect(html).toContain("disabled");
    expect(html).toContain('href="#/admin/system/pictures"');
    expect(html).toContain("Set up AI");
  });

  it("says to fix a setup that has a problem", () => {
    const html = button(true, status({ problem: "OpenAI didn't accept the API key." }));
    expect(html).toContain("Fix AI setup");
    expect(html).toContain("accept the API key");
  });

  it("works once ready, and has no link while loading", () => {
    expect(button(true, status({ ready: true }))).not.toMatch(/disabled|href/);
    expect(button(true, null)).toContain("disabled");
    expect(button(true, null)).not.toContain("href");
    // The status could not be asked: the server's own answer decides.
    expect(button(true, "unknown")).not.toContain("disabled");
  });
});

describe("the cover choice", () => {
  it("shows why and the setup link while pictures are off", () => {
    const ai = aiFor("pictures", true, status());
    const html = renderToStaticMarkup(
      <CoverOptions cover={{ source: null, available: false }} choice="auto" embedded={false} canUpload busy={false} onChoose={nothing} onPick={nothing} ai={{ can: true, blocked: "Needs a picture service first", setup: <AiSetupLink ai={ai} />, onMake: nothing }} />,
    );
    expect(html).toContain("Needs a picture service first");
    expect(html).toContain('href="#/admin/system/pictures"');
  });
});

describe("what the settings say", () => {
  const can = { text: true, pictures: false, listens: true };
  it("tells what a text model is good for", () => {
    expect(textModelNote("openai", can)).toContain("name tracks from the audio");
    expect(textModelNote("openrouter", can)).toContain("Can't name tracks");
    expect(textModelNote("gemini", { ...can, text: false })).toContain("Choose another");
    expect(textModelNote("custom", { text: null, pictures: null, listens: null })).toBe("");
  });
  it("tells whether a model makes pictures", () => {
    expect(pictureModelNote(can)).toContain("can't make pictures");
    expect(pictureModelNote({ ...can, pictures: true })).toBe("Can make pictures.");
    expect(pictureModelNote(undefined)).toBe("");
  });
  it("tells a saved problem from something that could not be checked", () => {
    expect(savedText({ problem: "Bad key" })).toContain("won't work yet");
    expect(savedText({ note: "Not checked." })).toBe("Saved. Not checked.");
    expect(savedText({ problem: "", note: "" })).toBe("Saved.");
  });
});
