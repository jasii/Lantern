import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createShelfStore, type CuratedChild } from "../lib/curatedShelves";
import type { Card } from "../lib/types";
import { ShelfButton, ShelfContext, ShelfPicker } from "./ShelfButton";

const card = { slug: "a", card: { Title: "Book a" }, tracks: [] } as unknown as Card;
const mia: CuratedChild = { id: "m", username: "Mia", slugs: ["a"] };
const sam: CuratedChild = { id: "s", username: "Sam", slugs: [] };

async function view(children: CuratedChild[], text = false) {
  vi.stubGlobal("fetch", async () => new Response(JSON.stringify({ children })));
  const store = createShelfStore();
  await store.load();
  return renderToStaticMarkup(
    <ShelfContext.Provider value={store}>
      <ShelfButton card={card} text={text} />
    </ShelfContext.Provider>,
  );
}

afterEach(() => vi.unstubAllGlobals());

describe("ShelfButton", () => {
  it("is not there without a curated child or outside a grown-up's library", async () => {
    expect(await view([])).toBe("");
    expect(renderToStaticMarkup(<ShelfButton card={card} />)).toBe("");
  });

  it("names the one child and shows the book is on the shelf", async () => {
    const html = await view([mia]);
    expect(html).toContain('class="card-shelf-btn active"');
    expect(html).toContain('aria-label="Remove from Mia&#x27;s shelf"');
    expect(html).not.toContain("aria-haspopup");
    expect(await view([sam], true)).toContain(">Add to Sam&#x27;s shelf</button>");
  });

  it("opens a menu when there are several children", async () => {
    const html = await view([mia, sam]);
    expect(html).toContain('aria-label="Add to a child&#x27;s shelf"');
    expect(html).toContain('aria-haspopup="dialog"');
  });

  it("lists each child in the menu, ticked when they have the book", () => {
    const html = renderToStaticMarkup(
      <ShelfPicker title="Book a" slug="a" children={[{ ...mia, on: true }, { ...sam, on: false }]} onToggle={() => {}} onClose={() => {}} />,
    );
    expect(html).toMatch(/aria-pressed="true".*Mia/);
    expect(html).toMatch(/aria-pressed="false".*Sam/);
    expect(html.match(/shelf-picker-check"><svg/g)).toHaveLength(1);
  });
});
