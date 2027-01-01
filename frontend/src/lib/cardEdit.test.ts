import { beforeEach, describe, expect, it, vi } from "vitest";
import type { Card } from "./types";

const sendJson = vi.fn();
vi.mock("./api", () => ({ sendJson: (...args: unknown[]) => sendJson(...args) }));

import { canRearrange, draftOf, draftProblem, editBody, mustDuplicateToRearrange, orderChanged, saveCardDetails, saveTrackOrder } from "./cardEdit";

const card = (): Card => ({
  slug: "a b",
  archiveName: "a.7z",
  archiveSize: 1,
  downloadUrl: "",
  tracks: [],
  card: { Title: "Old", Author: "Ann", Category: "Stories", AgeRange: "4-7", Languages: "en", Description: "A tale." },
});

beforeEach(() => {
  sendJson.mockReset();
});

describe("card edit form", () => {
  it("starts from what the card shows", () => {
    expect(draftOf(card())).toEqual({ title: "Old", author: "Ann", category: "Stories", age: "4-7", language: "en", description: "A tale." });
  });

  it("sends only changed, trimmed fields", () => {
    const before = draftOf(card());
    expect(editBody(before, { ...before, title: " New ", category: "Stories " })).toEqual({ title: "New" });
    expect(editBody(before, { ...before, age: "" })).toEqual({ age: "" });
  });

  it("refuses an empty title", () => {
    expect(draftProblem({ ...draftOf(card()), title: "  " })).not.toBe("");
    expect(draftProblem(draftOf(card()))).toBe("");
  });

  it("patches the card and returns its new details", async () => {
    const before = draftOf(card());
    sendJson.mockResolvedValue({ card: { ...card(), card: { Title: "New" } } });
    const meta = await saveCardDetails("a b", before, { ...before, title: "New" });
    expect(sendJson).toHaveBeenCalledWith("/api/admin/cards/a%20b", "PATCH", { title: "New" });
    expect(meta).toEqual({ Title: "New" });
  });

  it("makes no request when nothing changed", async () => {
    const before = draftOf(card());
    expect(await saveCardDetails("a", before, { ...before })).toBeNull();
    expect(sendJson).not.toHaveBeenCalled();
  });

  it("passes the server's error on", async () => {
    const before = draftOf(card());
    sendJson.mockRejectedValue(new Error("Title can't be empty"));
    await expect(saveCardDetails("a", before, { ...before, title: "x" })).rejects.toThrow("Title can't be empty");
  });
});

describe("track titles", () => {
  const tracked = (): Card => ({
    ...card(),
    tracks: [
      { num: 1, title: "Intro", duration: 1, audioUrl: "" },
      { num: 2, title: "Mine", originalTitle: "Chapter 2", duration: 1, audioUrl: "" },
      { num: 3, title: "Three", duration: 1, audioUrl: "" },
    ],
  });

  it("starts with the title each track shows", async () => {
    const { trackDraftOf } = await import("./cardEdit");
    expect(trackDraftOf(tracked())).toEqual({ 1: "Intro", 2: "Mine", 3: "Three" });
  });

  it("sends only changed, trimmed titles", async () => {
    const { trackTitleChanges } = await import("./cardEdit");
    expect(trackTitleChanges(tracked(), { 1: " Start ", 2: "Mine ", 3: "Three" })).toEqual({ "1": "Start" });
  });

  it("resets a renamed track with an empty title or the original typed back", async () => {
    const { trackTitleChanges } = await import("./cardEdit");
    expect(trackTitleChanges(tracked(), { 1: "", 2: "", 3: " " })).toEqual({ "2": "" });
    expect(trackTitleChanges(tracked(), { 1: "Intro", 2: " Chapter 2 ", 3: "Three" })).toEqual({ "2": "" });
  });

  it("offers a title reset only when the box differs from the track's own title", async () => {
    const { canResetTitle } = await import("./cardEdit");
    const [plain, renamed] = tracked().tracks;
    expect(canResetTitle(plain, "Intro")).toBe(false);
    expect(canResetTitle(plain, "")).toBe(true);
    expect(canResetTitle(renamed, "Mine")).toBe(true);
    expect(canResetTitle(renamed, "Chapter 2")).toBe(false);
  });

  it("offers icon removal by card source", async () => {
    const { canRemoveIcon } = await import("./cardEdit");
    const [track] = tracked().tracks;
    const abs: Card = { ...card(), source: "audiobookshelf" };
    expect(canRemoveIcon(card(), track)).toBe(false);
    expect(canRemoveIcon(card(), { ...track, iconChosen: true })).toBe(true);
    expect(canRemoveIcon(abs, track)).toBe(true);
    expect(canRemoveIcon(abs, { ...track, iconDefault: true })).toBe(false);
  });

  it("saves nothing when nothing changed, else PUTs the diff and returns the card", async () => {
    const { saveTrackTitles, trackDraftOf } = await import("./cardEdit");
    expect(await saveTrackTitles(tracked(), trackDraftOf(tracked()))).toBeNull();
    expect(sendJson).not.toHaveBeenCalled();
    sendJson.mockResolvedValue({ card: tracked() });
    await saveTrackTitles(tracked(), { 1: "Intro", 2: "Mine", 3: "Drei" });
    expect(sendJson).toHaveBeenCalledWith("/api/admin/cards/a%20b/tracks/titles", "PUT", { titles: { "3": "Drei" } });
  });
});

describe("track order", () => {
  const two = [1, 2].map((num) => ({ num, title: `T${num}`, duration: 60, audioUrl: "" }));
  const of = (extra: Partial<Card>): Card => ({ ...card(), tracks: two, ...extra });

  it("rearranges Audiobookshelf cards and cards made in Lantern, and asks for a copy of others", () => {
    expect(canRearrange(of({ source: "audiobookshelf" }))).toBe(true);
    expect(canRearrange(of({ card: { CardID: "lnt123" } }))).toBe(true);
    expect(mustDuplicateToRearrange(of({ card: { CardID: "abc" } }))).toBe(true);
    expect(canRearrange(of({ card: { CardID: "abc" } }))).toBe(false);
    expect(mustDuplicateToRearrange(of({ tracks: two.slice(0, 1) }))).toBe(false);
  });

  it("knows a changed order", () => {
    expect(orderChanged([1, 2, 3])).toBe(false);
    expect(orderChanged([2, 1, 3])).toBe(true);
  });

  it("sends the order with when it was last changed", async () => {
    sendJson.mockResolvedValue({ card: card() });
    await saveTrackOrder("a b", [2, 1], undefined);
    expect(sendJson).toHaveBeenCalledWith("/api/admin/cards/a%20b/tracks/order", "PUT", { order: [2, 1], changedAt: null });
    await saveTrackOrder("a", [2, 1], 12.5);
    expect(sendJson).toHaveBeenLastCalledWith("/api/admin/cards/a/tracks/order", "PUT", { order: [2, 1], changedAt: 12.5 });
  });
});
