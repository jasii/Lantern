import { isValidElement, type ReactElement, type ReactNode } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import type { Card, Track } from "../lib/types";
import { IconPicker } from "./IconPicker";
import { TrackIcons, TrackRow } from "./TrackIcons";

const tracks: Track[] = [
  { num: 1, title: "Intro", duration: 1, audioUrl: "", iconUrl: "/i/1.png" },
  { num: 2, title: "Mine", originalTitle: "Chapter 2", duration: 1, audioUrl: "" },
];
const card = { slug: "a", tracks } as unknown as Card;
const noop = () => {};
const view = (titles: Record<number, string>) => renderToStaticMarkup(<TrackIcons card={card} titles={titles} onTitles={noop} onChanged={noop} />);

/** The element with this aria-label in what a hookless component returned. */
function find(node: ReactNode, label: string): ReactElement<{ onClick: () => void }> | null {
  if (Array.isArray(node)) return node.map((n) => find(n, label)).find(Boolean) ?? null;
  if (!isValidElement<{ children?: ReactNode; "aria-label"?: string }>(node)) return null;
  return node.props["aria-label"] === label ? (node as ReactElement<{ onClick: () => void }>) : find(node.props.children, label);
}

describe("TrackIcons", () => {
  it("fills in each shown title beside its number, with an icon button on an ordinary card", () => {
    const html = view({ 1: "Intro", 2: "Mine" });
    expect(html).toContain('value="Intro"');
    expect(html).toContain('value="Mine"');
    expect(html).toContain('<span class="track-num" aria-hidden="true">1</span>');
    expect(html).toContain('aria-label="Change icon for Intro"');
    expect(html).toContain('src="/i/1.png"');
    expect(html).toContain('<span aria-hidden="true">2</span>'); // no icon: the number on the tile
  });

  it("shows Reset only where the box differs from the track's own title", () => {
    const html = view({ 1: "Intro", 2: "Mine" });
    expect(html).not.toContain("Reset title of track 1");
    expect(html).toContain("Reset title of track 2");
    expect(view({ 1: "Intro", 2: "Chapter 2" })).not.toContain("Reset title");
  });

  it("puts the original title back on Reset", () => {
    const onValue = vi.fn();
    find(TrackRow({ track: tracks[1], value: "Mine", onValue, onPickIcon: noop }), "Reset title of track 2")!.props.onClick();
    expect(onValue).toHaveBeenCalledWith("Chapter 2");
  });
});

describe("IconPicker remove choice", () => {
  const picker = (props: { canRemove?: boolean; restoresOriginal?: boolean }) => renderToStaticMarkup(<IconPicker trackTitle="Intro" onChoose={async () => {}} onClose={noop} {...props} />);

  it("says what removing does", () => {
    expect(picker({ restoresOriginal: true })).toContain(">Use the original icon</button>");
    expect(picker({})).toContain(">No icon</button>");
    expect(picker({ canRemove: false, restoresOriginal: true })).not.toContain("original icon");
  });
});
