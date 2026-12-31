import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type { ListeningFor, User } from "../lib/types";
import { ListeningForFields } from "./ListeningForFields";
import type { Member } from "./types";

const kid = (id: string, username: string): Member => ({ id, username, role: "kid", is_active: 1, has_pin: 0 });
const user: User = { id: "p", username: "Pat", role: "parent" };
const draw = (value: ListeningFor, kids: Member[] | null) =>
  renderToStaticMarkup(<ListeningForFields user={user} kids={kids} value={value} onChange={() => {}} />);
const ticks = (html: string) => (html.match(/<input type="checkbox"[^>]*>/g) ?? []).map((box) => box.includes("checked"));

describe("ListeningForFields", () => {
  const kids = [kid("a", "Bo"), kid("b", "Ada")];

  it("shows the choice, the adult first", () => {
    const html = draw({ me: true, children: [] }, kids);
    expect(ticks(html)).toEqual([true, false, false]);
    expect(html).toContain("Pat (you)");
    expect(ticks(draw({ me: false, children: ["b"] }, kids))).toEqual([false, false, true, false]);
    expect(ticks(draw({ me: true, children: ["a", "b"] }, kids))).toEqual([true, true, true, false]);
  });

  it("offers to use up daily listening time only while a child is picked, off at first", () => {
    const label = "Use up their daily listening time";
    expect(draw({ me: true, children: [] }, kids)).not.toContain(label);
    const html = draw({ me: true, children: ["a"] }, kids);
    expect(html).toContain(label);
    expect(ticks(html)).toEqual([true, true, false, false]);
    expect(ticks(draw({ me: true, children: ["a"], usesDailyTime: true }, kids))).toEqual([true, true, false, true]);
  });

  it("waits for the children before showing any box", () => {
    expect(ticks(draw({ me: true, children: [] }, null))).toEqual([]);
  });
});
