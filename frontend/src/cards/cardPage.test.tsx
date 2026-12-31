import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { cardsPagesFor } from "../lib/addCards";
import { DuplicateCard, DuplicateContext } from "../library/duplicate";
import { TrackOrderHead } from "../library/TrackOrderHead";
import type { EditTrack } from "../lib/cardsCreate";
import { PageHead } from "./bits";
import { MakeBar } from "./CardParts";
import { CardsContext } from "./context";
import { CoverOptions } from "./CoverSheet";
import { CreateCard } from "./CreateCard";
import { SplitView, type Way } from "./SplitView";
import { StartRows } from "./StartRows";
import { TrackPlayer } from "./TrackPlayer";
import { TrackList } from "./TrackList";
import { TrackSheet } from "./TrackSheet";

const nothing = () => {};
const chapters = [{ title: "One", start: 0, end: 1380 }, { title: "Two", start: 1380, end: 2760 }];
const track = (id: string, extra: Partial<EditTrack> = {}): EditTrack => ({ id, name: `${id}.mp3`, duration: 192, guess: `Guess ${id}`, title: `Title ${id}`, chapters: [], fileChapters: [], splitMarks: false, split: null, iconNum: null, ...extra });

describe("the start page rows", () => {
  const view = (admin: boolean) => renderToStaticMarkup(<StartRows allowed={cardsPagesFor(admin)} admin={admin} onFiles={nothing} onPage={nothing} archive={admin && <span>Finished card files</span>} />);

  it("gives the admin every way, in order", () => {
    const html = view(true);
    const titles = ["New card from", "Files", "Free stories", "Audiobookshelf", "An original card", "More", "Print card covers", "Finished card files"];
    const places = titles.map((t) => html.indexOf(`>${t}<`));
    expect(places.every((p) => p >= 0)).toBe(true);
    expect([...places].sort((a, b) => a - b)).toEqual(places);
    expect(html).toContain("Audio files or a .zip");
  });

  it("opens the Files page from the Files row", () => {
    expect(view(false)).toMatch(/<a [^>]*href="#\/cards\/create"[^>]*>(?:(?!<\/a>).)*>Files</);
  });

  it("gives a parent only files and an original card", () => {
    const html = view(false);
    expect(html).toContain(">Files<");
    expect(html).toContain(">An original card<");
    expect(html).not.toMatch(/Free stories|Audiobookshelf|Print card covers|>More</);
  });
});

describe("a page's heading", () => {
  it("has a way back only for a step inside a page", () => {
    expect(renderToStaticMarkup(<PageHead title="Print card covers" />)).not.toContain("<button");
    expect(renderToStaticMarkup(<PageHead title="Pick videos" back={{ label: "YouTube", onClick: nothing }} />)).toMatch(/<button[^>]*>.*YouTube<\/button>/);
  });
});

describe("the card page", () => {
  const html = renderToStaticMarkup(
    <CardsContext.Provider value={{ openCard: async () => {}, libraryChanged: nothing }}>
      <CreateCard onLeave={nothing} onReset={nothing} />
    </CardsContext.Provider>,
  );

  it("starts with audio and says nothing about why the button is off", () => {
    for (const text of ["New card", "Title", "Author", "Details", "Category, age, language", "Sound and splitting", "Add audio", "No audio yet", "Make card"]) expect(html).toContain(text);
    expect(html).not.toContain('id="cc-make-why"');
    expect(html).not.toContain("separate books");
  });
});

describe("the track list", () => {
  it("shows a compact row for each track", () => {
    const html = renderToStaticMarkup(
      <TrackList tracks={[track("a"), track("b", { title: "", duration: 2760, fileChapters: chapters }), track("c", { split: true })]} splitChapters={false} planned={new Map([["c", Array.from({ length: 6 }, (_, i) => ({ trackId: "c", title: `P${i}`, guess: `P${i}`, start: i, end: i + 1, unnamed: false, icon: null }))]])} opened={{ c: false }} onOpen={nothing} onArrange={nothing} />,
    );
    expect(html).toContain("Title a");
    expect(html).toContain("3:12");
    expect(html).toContain("Guess b");
    expect(html).toContain("46 min, 2 chapters");
    expect(html).toContain("6 tracks");
    expect(html.match(/class="cc-handle"/g)).toHaveLength(3);
    expect(html).not.toContain("<input");
  });
});

describe("splitting a track", () => {
  const view = (t: EditTrack, way: Way) => renderToStaticMarkup(<SplitView draftId="d" track={t} chapterPieces={null} way={way} onWay={nothing} onChoice={nothing} onPlay={nothing} />);

  it("offers chapters only to a file that has them", () => {
    expect(view(track("a", { fileChapters: chapters }), "chapters")).toMatch(/>Chapters<\/button>.*>Pauses<.*>Times<.*One.*23:00/);
    expect(view(track("a"), "times")).not.toContain(">Chapters<");
  });

  it("listens for pauses", () => {
    const html = view(track("a"), "pauses");
    for (const text of ["Fewer", "Normal", "More pieces", "Listening for pauses…"]) expect(html).toContain(text);
  });

  it("starts the times from saved marks", () => {
    const html = view(track("a", { duration: 2760, splitMarks: true, chapters }), "times");
    expect(html).toContain("0:00 One\n23:00 Two</textarea>");
    expect(html).toContain("2 times found.");
  });

  it("offers move, split and remove on the track page", () => {
    const html = renderToStaticMarkup(
      <TrackSheet draftId="d" track={track("a")} index={0} count={2} splitChapters={false} pieces={0} onEdit={nothing} onMove={nothing} onRemove={nothing} onReply={nothing} onClose={nothing} />,
    );
    for (const text of ["Follows its place", "Move up", "Move down", "Split this track", "Remove from card"]) expect(html).toContain(text);
    expect(html).toContain('src="/api/admin/cards/drafts/d/tracks/a/audio"');
  });
});

describe("the player", () => {
  it("shows the sections of a split and names the one playing", () => {
    const html = renderToStaticMarkup(<TrackPlayer src="a.mp3" duration={2760} sections={chapters} />);
    expect(html.match(/class="cc-tick"/g)).toHaveLength(1);
    expect(html).toContain('style="left:50%"');
    expect(html).toContain(">One</p>");
    expect(html).toContain('aria-valuetext="One, 0:00 of 46:00"');
  });

  it("is a plain bar without sections", () => {
    for (const sections of [undefined, chapters.slice(0, 1)]) {
      const html = renderToStaticMarkup(<TrackPlayer src="a.mp3" duration={2760} sections={sections} />);
      expect(html).toContain('type="range"');
      expect(html).toContain('aria-valuetext="0:00 of 46:00"');
      expect(html).not.toMatch(/cc-seek|cc-tick|cc-section/);
    }
  });
});

describe("the cover choices", () => {
  const view = (source: "upload" | "embedded" | null, embedded = false) =>
    renderToStaticMarkup(<CoverOptions choice="auto" cover={{ available: !!source, source }} embedded={embedded} canUpload busy={false} onChoose={nothing} onPick={nothing} />);
  const picked = (html: string) => /checked=""\/><span>([^<]+)</.exec(html)?.[1];

  it("picks the one that will be used", () => {
    expect(picked(view("upload"))).toBe("Your picture");
    expect(picked(view("embedded", true))).toBe("Picture from the audio");
    expect(picked(view(null))).toBe("Just the title");
    expect(view(null)).not.toContain("Picture from the audio");
    expect(view(null)).toContain("Choose a picture");
  });

  it("says where an imported picture came from", () => {
    const from = (source?: string | null) =>
      renderToStaticMarkup(<CoverOptions choice="auto" cover={{ available: true, source: "upload", from: source }} embedded={false} canUpload busy={false} onChoose={nothing} onPick={nothing} />);
    expect(picked(from("youtube"))).toBe("Picture from YouTube");
    expect(from("youtube")).toContain("Use your own picture");
    expect(picked(from("podcast"))).toBe("Picture from the podcast");
    for (const own of [null, undefined, "something new"]) expect(picked(from(own))).toBe("Your picture");
  });
});

describe("the bar", () => {
  const bar = (props: Partial<Parameters<typeof MakeBar>[0]>) => renderToStaticMarkup(<MakeBar count={12} seconds={2460} why="" failed={false} disabled={false} starting={false} onMake={nothing} {...props} />);

  it("counts the tracks", () => {
    expect(bar({})).toContain("<strong>12 tracks</strong><span>41 min</span>");
  });

});

describe("the cover made with AI", () => {
  const view = (cover: { available: boolean; ai?: boolean }, can: boolean, blocked = "") =>
    renderToStaticMarkup(<CoverOptions cover={{ source: null, ...cover }} choice="auto" embedded={false} canUpload busy={false} onChoose={nothing} onPick={nothing} ai={{ can, blocked, onMake: nothing }} />);

  it("is offered to whoever can make one, with what stands in the way", () => {
    expect(view({ available: false }, true)).toContain("A new picture from the title and description");
    expect(view({ available: false }, true, "Give the card a title first")).toContain("Give the card a title first");
    expect(view({ available: false }, false)).not.toContain("Made with AI");
  });

  it("shows the one the draft has, with another on offer only to the maker", () => {
    expect(view({ available: true, ai: true }, false)).toContain("Made with AI");
    expect(view({ available: true, ai: true }, false)).not.toContain("Make another");
    expect(view({ available: true, ai: true }, true)).toContain("Make another");
  });
});

describe("the track order line", () => {
  it("is locked until asked", () => {
    const view = (unlocked: boolean, changed: boolean) => renderToStaticMarkup(<TrackOrderHead unlocked={unlocked} changed={changed} onToggle={nothing} onReset={nothing} />);
    expect(view(false, false)).toContain(">Unlock<");
    expect(view(false, false)).not.toMatch(/Drag the handles|Reset order/);
    expect(view(true, false)).toContain("Drag the handles to change the order");
    expect(view(true, true)).toContain("Pictures that show a number are updated when you save");
    expect(view(true, true)).toContain("Reset order");
  });
});

describe("Duplicate card", () => {
  it("is there only for whoever may add cards", () => {
    expect(renderToStaticMarkup(<DuplicateCard slug="s" onLeave={nothing} />)).toBe("");
    expect(renderToStaticMarkup(<DuplicateContext.Provider value={nothing}><DuplicateCard slug="s" onLeave={nothing} /></DuplicateContext.Provider>)).toContain("Duplicate card");
  });
});
