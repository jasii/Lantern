/** Repeat on the web player: off, the whole card, or one track. Pure rules, so they can be tested without audio. */

export type RepeatMode = "off" | "card" | "track";

/** What a press does: off, then the whole card, then the track, then off. */
export const nextRepeat = (mode: RepeatMode): RepeatMode => (mode === "off" ? "card" : mode === "card" ? "track" : "off");

/** The visible words on the button. */
export const repeatLabel = (mode: RepeatMode): string => (mode === "card" ? "Repeating card" : mode === "track" ? "Repeating track" : "Repeat off");

/** The screen reader words: the state, and what a press does. */
export const repeatDescription = (mode: RepeatMode): string =>
  mode === "card"
    ? "Repeating card. Press to repeat the track"
    : mode === "track"
      ? "Repeating track. Press to turn repeat off"
      : "Repeat off. Press to repeat the card";

/** The button shows when the layout has it, or whenever repeat is on, so it can always be turned off. */
export const showRepeatButton = (layoutShowsRepeat: boolean, mode: RepeatMode): boolean => layoutShowsRepeat || mode !== "off";

/** What happens when a track ends: play a track, finish the card, or stop without finishing it (a repeating card never finishes). */
export type AfterEnd = { kind: "play"; index: number } | { kind: "finish" } | { kind: "stop" };

/**
 * Decides what follows the end of track [index] of [length]. [stopAtBookEnd] is a sleep timer set to the end of the
 * story: it wins over repeat, so the card stops where its end (or, repeating one track, that track's end) is reached.
 */
export function afterTrackEnd(mode: RepeatMode, index: number, length: number, stopAtBookEnd = false): AfterEnd {
  const last = index >= length - 1;
  if (mode === "track") return stopAtBookEnd ? { kind: "stop" } : { kind: "play", index };
  if (!last) return { kind: "play", index: index + 1 };
  if (mode === "card") return stopAtBookEnd ? { kind: "stop" } : { kind: "play", index: 0 };
  return { kind: "finish" };
}
