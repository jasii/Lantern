import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type { EditTrack } from "../lib/cardsCreate";
import { CardsContext } from "./context";
import { CreateCard } from "./CreateCard";
import { PicturesRow } from "./PicturesRow";
import { TrackIconPicker } from "./TrackIconPicker";
import { TrackList } from "./TrackList";

const nothing = () => {};
const track = (id: string, extra: Partial<EditTrack> = {}): EditTrack => ({ id, name: `${id}.mp3`, duration: 60, guess: id, title: id, chapters: [], fileChapters: [], splitMarks: false, split: null, iconNum: null, ...extra });
const row = (props: Partial<Parameters<typeof PicturesRow>[0]>) => renderToStaticMarkup(<PicturesRow on ready found={7} of={12} failed={false} onChange={nothing} onRetry={nothing} {...props} />);

describe("the switch", () => {
  it("counts the matches, and offers another try after a failure", () => {
    expect(row({})).toContain("Pictures for 7 of 12 tracks");
    expect(row({ on: false })).toContain("Tracks with no match keep their number");
    const failed = row({ failed: true });
    expect(failed).toContain("look for pictures.");
    expect(failed).toContain("Try again");
    expect(failed).not.toContain("Pictures for 7");
  });
});

describe("a draft that asks for pictures", () => {
  const page = (prefill: { autoIcons?: boolean }) =>
    renderToStaticMarkup(
      <CardsContext.Provider value={{ openCard: async () => {}, libraryChanged: nothing }}>
        <CreateCard preset={{ draftId: "d", prefill }} onLeave={nothing} onReset={nothing} />
      </CardsContext.Provider>,
    );
  const on = (html: string) => html.split("<button").find((b) => b.includes('role="switch"') && b.includes("Pictures from track names"))?.match(/aria-checked="(true|false)"/)?.[1];

  it("opens with the switch on, and off otherwise", () => {
    expect(on(page({ autoIcons: true }))).toBe("true");
    expect(on(page({}))).toBe("false");
  });
});

describe("the track rows", () => {
  it("shows the chosen or matched picture, else the number", () => {
    const html = renderToStaticMarkup(
      <TrackList
        tracks={[track("a"), track("b", { picture: { id: "x", url: "/api/icons/chosen.png" } }), track("c")]}
        splitChapters={false}
        planned={new Map()}
        matched={new Map([["a", { url: "/api/icons/matched.png" }]])}
        onOpen={nothing}
        onArrange={nothing}
      />,
    );
    expect(html).toContain('src="/api/icons/matched.png"');
    expect(html).toContain('src="/api/icons/chosen.png"');
    expect(html.match(/class="cc-num"/g)).toHaveLength(1);
  });
});

describe("the icon picker", () => {
  const view = (iconNum: number | null, fromNames = false) =>
    renderToStaticMarkup(<TrackIconPicker trackTitle="Fox" position={3} iconNum={iconNum} picture={null} fromNames={fromNames} onChoose={nothing} onClose={nothing} />);

  it("has pictures and numbers, and names the reset by the switch", () => {
    const numbers = view(7);
    expect(numbers).toContain('aria-label="Number 100"');
    expect(numbers).toContain("Use its place in the list (3)");
    const pictures = view(null, true);
    expect(pictures).toContain('aria-label="Search icons"');
    expect(pictures).toContain("Use the picture from its name");
    // Only once the server says it can.
    expect(pictures).not.toContain("Make one with AI");
  });
});
