/** Pictures for the tracks of a card being made: the library search, the match by track name, drawing, and the words. */
import { getJson, sendJson } from "./api";
import { willSplit } from "./cardSplit";
import type { EditTrack } from "./cardsCreate";
import { ICON_PAGE_SIZE, type IconPage } from "./iconPicker";

export const CARD_ICONS_URL = "/api/admin/cards/icons";

/** A library picture a track can take. */
export interface Picture {
  id: string;
  url: string;
}

export const cardIconsUrl = (query: string, page: number) => `${CARD_ICONS_URL}?q=${encodeURIComponent(query.trim())}&page=${page}&page_size=${ICON_PAGE_SIZE}`;
export const fetchCardIcons = (query: string, page: number) => getJson<IconPage>(cardIconsUrl(query, page));
export const matchIcons = (titles: readonly string[]) => sendJson<{ icons: (Picture | null)[] }>(`${CARD_ICONS_URL}/match`, "POST", { titles });
export const drawIcon = (title: string) => sendJson<Picture>(`${CARD_ICONS_URL}/draw`, "POST", { title });

export interface Wanted {
  id: string;
  /** The title as shown. */
  title: string;
}

/** The tracks a picture from the name would go to: no icon chosen, and staying whole. */
export const wantsPicture = (tracks: readonly EditTrack[], splitChapters: boolean): Wanted[] =>
  tracks.filter((t) => t.iconNum === null && !t.picture && !willSplit(t, splitChapters)).map((t) => ({ id: t.id, title: t.title.trim() || t.guess }));

/** What the last match found, by track id, with the title it was found for. */
export type Matches = ReadonlyMap<string, { title: string; picture: Picture | null }>;

export const matchesOf = (asked: readonly Wanted[], icons: readonly (Picture | null)[]): Matches => new Map(asked.map((w, i) => [w.id, { title: w.title, picture: icons[i] ?? null }]));

/** The pictures to show now: only those found for the title the track still has. */
export function shownMatches(wanted: readonly Wanted[], matches: Matches): Map<string, Picture> {
  const shown = new Map<string, Picture>();
  for (const w of wanted) {
    const found = matches.get(w.id);
    if (found?.picture && found.title === w.title) shown.set(w.id, found.picture);
  }
  return shown;
}

export const PICTURES_HINT = "Tracks with no match keep their number";

/** Under the switch. `ready` once every wanted title has been asked about. */
export function picturesHint({ on, ready, found, of }: { on: boolean; ready: boolean; found: number; of: number }): string {
  if (!on || !ready || !of) return PICTURES_HINT;
  return found ? `Pictures for ${found} of ${of} ${of === 1 ? "track" : "tracks"}` : "No pictures match these names";
}

/** Under "Icon" on the track page. `fromName` when a match by name is what the track shows. */
export function iconHint(track: Pick<EditTrack, "iconNum" | "picture">, fromName: boolean): string {
  if (track.picture) return "Chosen picture";
  if (track.iconNum !== null) return `Number ${track.iconNum}`;
  return fromName ? "From its name" : "Follows its place";
}
