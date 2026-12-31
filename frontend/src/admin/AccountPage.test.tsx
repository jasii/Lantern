import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { AccountForm } from "./AccountPage";
import type { Account } from "./types";

// The player layout's preview makes an audio element, which only a browser has.
vi.stubGlobal("Audio", class {});

const account = (extra: Partial<Account> = {}): Account => ({
  id: "a", username: "Rowan", role: "kid", is_active: true, has_pin: false, max_volume: 60, created_at: 0, listenSec: 0, plays: 0, apps: [], ...extra,
});
const draw = (who: Account | null, self = false) =>
  renderToStaticMarkup(<AccountForm account={who} self={self} onClose={() => {}} onSaved={() => {}} onDeleted={() => {}} />);
const legends = (html: string) => [...html.matchAll(/<legend>(.*?)<\/legend>/g)].map((m) => m[1]);
const roles = (html: string) => [...html.matchAll(/<option[^>]*>(.*?)<\/option>/g)].map((m) => m[1]);
const chosen = (html: string) => /<option[^>]*selected[^>]*>(.*?)<\/option>/.exec(html)?.[1];

describe("AccountForm", () => {
  it("has the boxes and the player layout of a child's page", () => {
    const html = draw(account({ role: "parent" }));
    expect(html).toContain("Edit Rowan");
    expect(legends(html)).toEqual(["Profile", "PIN", "Sign-in and role", "Volume", "Player layout"]);
    expect(html).toContain("Upload photo");
    expect(html).toContain("Delete account");
  });

  it("shows someone who joined a family as a parent, not as a child", () => {
    expect(chosen(draw(account({ role: "parent" })))).toBe("Parent");
  });

  it("draws no stray 0 for an account without a PIN", () => {
    expect(draw(account({ has_pin: 0 as unknown as boolean }))).not.toMatch(/>0</);
  });

  it("offers Parent only to someone who already is one", () => {
    expect(roles(draw(account()))).toEqual(["Child", "Admin"]);
    expect(roles(draw(null))).toEqual(["Child", "Admin"]);
  });

  it("sends you elsewhere for your own password and PIN, and never offers to delete you", () => {
    const html = draw(account({ role: "admin", has_pin: true, households: [{ id: "h", name: "Home", role: "owner" }] }), true);
    expect(html).toContain('href="#/settings"');
    expect(html).toContain('href="#/family/account"');
    expect(html).not.toContain('type="password"');
    expect(html).not.toContain("Delete account");
    expect(html).toMatch(/<select[^>]*disabled/);
  });

  it("asks a new account for a password and leaves the photo and player for later", () => {
    const html = draw(null);
    expect(html).toMatch(/id="account-password"[^>]*required/);
    expect(legends(html)).not.toContain("Player layout");
    expect(html).not.toContain("Upload photo");
    expect(html).not.toContain("Can sign in");
  });
});
