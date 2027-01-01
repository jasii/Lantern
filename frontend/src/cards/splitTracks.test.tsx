import type { ReactNode } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type { EditTrack } from "../lib/cardsCreate";
import type { PlanPiece } from "../lib/cardSplit";
import { AiContext } from "../components/Ai";
import type { AiStatus, FeatureStatus } from "../lib/ai";
import { MakeWithAi } from "./TrackIconPicker";
import { TrackList } from "./TrackList";
import { TrackSheet } from "./TrackSheet";

const nothing = () => {};
const track = (id: string, extra: Partial<EditTrack> = {}): EditTrack => ({ id, name: `${id}.mp3`, duration: 2760, guess: id, title: `Book ${id}`, chapters: [], fileChapters: [], splitMarks: false, split: null, iconNum: null, ...extra });
const pieces = (n: number): PlanPiece[] => Array.from({ length: n }, (_, i) => ({ trackId: "a", title: `Part ${i + 1}`, guess: `Part ${i + 1}`, start: i * 60, end: i * 60 + 75, unnamed: true, icon: { id: "p", url: `/match${i}.png` } }));
const list = (n: number, props: Partial<Parameters<typeof TrackList>[0]> = {}) =>
  renderToStaticMarkup(<TrackList tracks={[track("a", { split: true }), track("b")]} splitChapters={false} planned={new Map([["a", pieces(n)]])} onOpen={nothing} onArrange={nothing} {...props} />);

const ready: FeatureStatus = { ready: true, problem: "", setup: "text" };
/** As the server admin sees it. */
const asAdmin = (node: ReactNode, status: Partial<AiStatus> = {}) =>
  renderToStaticMarkup(<AiContext.Provider value={{ admin: true, status: { text: ready, pictures: ready, naming: ready, ...status }, reload: nothing }}>{node}</AiContext.Provider>);
const adminList = (n: number, props: Partial<Parameters<typeof TrackList>[0]> = {}, status?: Partial<AiStatus>) =>
  asAdmin(<TrackList tracks={[track("a", { split: true }), track("b")]} splitChapters={false} planned={new Map([["a", pieces(n)]])} onOpen={nothing} onArrange={nothing} {...props} />, status);

describe("a split file in the list", () => {
  it("has a header with no number or icon, and an open and close control", () => {
    const html = list(8);
    expect(html).toContain(">8 tracks<");
    expect(html).toContain('aria-expanded="true"');
    expect(html).toContain('aria-label="Hide the 8 tracks"');
    expect(html).toContain("cc-track-icon is-cut");
    // The next file comes after the eight.
    expect(html).toContain(">Track 9: </span>");
  });

  it("has a row for each track with its number, name, length and icon button", () => {
    const html = list(2, { tracks: [track("a", { split: true, pieces: { "60000-135000": { start: 60, end: 135, title: "Mine" } } })] });
    expect(html).toContain('value="Part 1"');
    expect(html).toContain('value="Mine"');
    expect(html).toContain('aria-label="Title of track 2"');
    expect(html).toContain('aria-label="Change the icon for track 2, Mine"');
    expect(html).toContain('<span class="cc-piece-time">1:15</span>');
    expect(html).not.toContain("/match0.png");
    expect(list(2, { fromNames: true })).toContain("/match0.png");
  });

  it("starts closed past 30, and follows the person's choice", () => {
    const html = list(31);
    expect(html).toContain('aria-label="Show the 31 tracks"');
    expect(html).not.toContain("track-title-input");
    expect(list(31, { opened: { a: true } })).toContain("track-title-input");
    expect(list(8, { opened: { a: false } })).not.toContain("track-title-input");
  });

  it("offers names from the audio only to the admin, when something is unnamed", () => {
    expect(list(8)).not.toContain("with AI");
    const html = adminList(8);
    expect(html).toContain("Name 8 tracks with AI");
    expect(html).toContain("Sends the first minute or so of each track");
    expect(adminList(8, { planned: new Map([["a", pieces(8).map((p) => ({ ...p, unnamed: false }))]]) })).not.toContain("with AI");
  });

  it("grays naming out until the AI can listen, with why and the way to set it up", () => {
    const html = adminList(8, {}, { naming: { ready: false, problem: "Naming tracks from the audio needs OpenAI or Google Gemini.", setup: "text" } });
    expect(html).toMatch(/<button[^>]*disabled[^>]*>Name 8 tracks with AI/);
    expect(html).toContain("needs OpenAI or Google Gemini");
    expect(html).toContain('href="#/admin/system/ai"');
  });
});

describe("an order of the person's own", () => {
  const at = (i: number) => ({ trackId: "a", start: i * 60, end: i * 60 + 75 });
  const b = { trackId: "b", start: 0, end: 2760 };

  it("heads each run, and names the file on a piece that is alone", () => {
    const html = adminList(4, { order: [at(0), at(1), b, at(2), at(3)] });
    expect(html.match(/>2 of its 4 tracks</g)).toHaveLength(2);
    expect(html.match(/Name 4 tracks with AI/g)).toHaveLength(1);
    const lone = list(3, { order: [at(0), b, at(1), at(2)] });
    expect(lone).toContain('<span class="cc-piece-time">1:15, Book a</span>');
    expect(lone).toContain(">2 of its 3 tracks<");
  });

  it("gives every row and header a handle that says what it moves", () => {
    const html = list(2);
    expect(html).toContain('aria-label="Move the 2 tracks from Book a"');
    expect(html).toContain('aria-label="Move track 2, Part 2"');
    expect(html).toContain('aria-label="Move track 3, Book b"');
    expect(html).toContain(">Move track 3, Book b<!-- --> up</button>".replace("<!-- -->", ""));
    expect(html.match(/class="cc-handle"/g)).toHaveLength(4);
  });
});

describe("a split file's own page", () => {
  it("has no icon row, place or move controls", () => {
    const html = renderToStaticMarkup(
      <TrackSheet draftId="d" track={track("a", { split: true })} index={0} count={1} splitChapters={false} pieces={8} onEdit={nothing} onMove={nothing} onRemove={nothing} onReply={nothing} onClose={nothing} />,
    );
    expect(html).not.toContain(">Icon<");
    expect(html).toContain(">Title<");
    expect(html).not.toMatch(/Move up|Track 1 of/);
  });
});

describe("making an icon with AI", () => {
  const button = (title: string, drawing = false) => <MakeWithAi title={title} drawing={drawing} onDraw={nothing} />;
  const view = (title: string, drawing = false) => asAdmin(button(title, drawing));

  it("is only there for the admin, and needs a name", () => {
    expect(renderToStaticMarkup(button("Fox"))).toBe("");
    expect(view("Fox")).toContain(">Make one with AI<");
    expect(view("Fox")).not.toContain("disabled");
    expect(view("")).toContain("disabled");
    expect(view("Fox", true)).toContain("Making…");
  });
});
