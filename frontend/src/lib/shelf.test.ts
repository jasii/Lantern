import { describe, expect, it } from "vitest";
import { shelfCards } from "./shelf";
import type { Card } from "./types";

const card = (slug: string, title: string, extra: Partial<Card> = {}) =>
  ({ slug, archiveName: slug, card: { Title: title }, tracks: [{ num: 1 }], ...extra }) as unknown as Card;

describe("shelfCards", () => {
  it("drops cards with no tracks", () => {
    const list = shelfCards([card("a", "A"), card("b", "B", { tracks: [] })]);
    expect(list.map((c) => c.slug)).toEqual(["a"]);
  });

  it("sorts by title", () => {
    const list = shelfCards([card("z", "Zebra"), card("a", "Apple")]);
    expect(list.map((c) => c.slug)).toEqual(["a", "z"]);
  });

  it("puts unfinished cards first", () => {
    const started = card("z", "Zebra", { progress: { track_num: 2, position_sec: 5, is_finished: false } } as Partial<Card>);
    const list = shelfCards([card("a", "Apple"), started]);
    expect(list.map((c) => c.slug)).toEqual(["z", "a"]);
  });

  it("does not change the input list", () => {
    const input = [card("z", "Zebra"), card("a", "Apple")];
    shelfCards(input);
    expect(input.map((c) => c.slug)).toEqual(["z", "a"]);
  });
});
