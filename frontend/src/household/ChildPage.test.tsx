import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import type { Account } from "../admin/types";
import { ChildPage } from "./ChildPage";

// The player layout's preview makes an audio element, which only a browser has.
vi.stubGlobal("Audio", class {});

const draw = (admin: boolean) => {
  // Without a saved child the page draws at once: nothing has to load first.
  const account: Account = { id: "a", username: "Rowan", role: "kid", is_active: true, has_pin: false, max_volume: 60, created_at: 0, listenSec: 0, plays: 0, apps: [] };
  return renderToStaticMarkup(
    <ChildPage child={null} account={admin ? account : undefined} cards={[]} familyName="The Oaks" isOwner onClose={() => {}} onRemoved={() => {}} onLeave={() => {}} />,
  );
};
const legends = (html: string) => [...html.matchAll(/<legend>(.*?)<\/legend>/g)].map((m) => m[1]);
const PARENTS = ["Profile", "Birthday and age", "PIN", "Listening rules", "One book only", "Offline listening", "Casting", "Curated shelf", "Player layout"];

describe("ChildPage", () => {
  it("shows a parent every rule but not the account's own settings", () => {
    expect(legends(draw(false))).toEqual(PARENTS);
  });

  it("adds sign-in and volume for the server admin", () => {
    const html = draw(true);
    expect(legends(html).filter((l) => !PARENTS.includes(l))).toEqual(["Sign-in and role", "Volume"]);
    expect(legends(html)).toEqual(expect.arrayContaining(PARENTS));
    expect(html).toContain("Max volume: <output>60%</output>");
  });
});
