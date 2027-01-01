/** Which controls the player shows for a profile. Preset flag values mirror backend/player_layout.py. */

export const FLAG_KEYS = [
  "showScrubber",
  "canSeek",
  "showPrevNext",
  "showVolume",
  "showSpeed",
  "showRepeat",
  "showSleep",
  "showTrackList",
  "showTrackIcon",
] as const;

export type FlagKey = (typeof FLAG_KEYS)[number];
export type PresetName = "standard" | "simple" | "driving" | "bedtime" | "custom";
export type Flags = Record<FlagKey, boolean>;
export interface PlayerLayout extends Flags {
  preset: PresetName;
}

export const PRESET_NAMES: readonly PresetName[] = ["standard", "simple", "driving", "bedtime", "custom"];

const STANDARD: Flags = {
  showScrubber: true,
  canSeek: true,
  showPrevNext: true,
  showVolume: true,
  showSpeed: true,
  showRepeat: true,
  showSleep: true,
  showTrackList: true,
  showTrackIcon: true,
};

export const PRESETS: Record<PresetName, Flags> = {
  standard: { ...STANDARD },
  simple: { ...STANDARD, canSeek: false, showVolume: false, showSpeed: false, showRepeat: false, showSleep: false, showTrackList: false },
  driving: {
    ...STANDARD,
    showScrubber: false,
    canSeek: false,
    showVolume: false,
    showSpeed: false,
    showRepeat: false,
    showSleep: false,
    showTrackList: false,
    showTrackIcon: false,
  },
  bedtime: { ...STANDARD, canSeek: false, showPrevNext: false, showSpeed: false, showRepeat: false, showTrackList: false, showVolume: false },
  custom: { ...STANDARD },
};

export const PRESET_LABELS: Record<PresetName, { name: string; hint: string }> = {
  standard: { name: "Standard", hint: "Everything on." },
  simple: { name: "Simple", hint: "Play, previous, next and a progress bar." },
  driving: { name: "Driving", hint: "Big play, previous and next only." },
  bedtime: { name: "Bedtime", hint: "Play, sleep timer and progress." },
  custom: { name: "Custom", hint: "Pick each control yourself." },
};

export const FLAG_LABELS: Record<FlagKey, { label: string; hint?: string }> = {
  showScrubber: { label: "Progress bar" },
  canSeek: { label: "Drag the progress bar", hint: "Off makes it read-only." },
  showPrevNext: { label: "Previous and next" },
  showVolume: { label: "Volume" },
  showSpeed: { label: "Speed" },
  showRepeat: { label: "Repeat", hint: "Loop the track or the whole card." },
  showSleep: { label: "Sleep timer" },
  showTrackList: { label: "Track list" },
  showTrackIcon: { label: "Track icon" },
};

export const STANDARD_LAYOUT: PlayerLayout = { preset: "standard", ...STANDARD };

/** The full layout for whatever the server (or nothing, for an older server) sent. */
export function resolveLayout(raw: unknown): PlayerLayout {
  const data = raw && typeof raw === "object" ? (raw as Record<string, unknown>) : {};
  const preset = PRESET_NAMES.includes(data.preset as PresetName) ? (data.preset as PresetName) : "standard";
  const out: PlayerLayout = { preset, ...PRESETS[preset] };
  for (const key of FLAG_KEYS) if (typeof data[key] === "boolean") out[key] = data[key] as boolean;
  return out;
}

/** Choosing a preset fills in its flags. */
export const applyPreset = (preset: PresetName): PlayerLayout => ({ preset, ...PRESETS[preset] });

/** Flipping a flag leaves the preset: the layout becomes Custom. */
export const toggleFlag = (layout: PlayerLayout, key: FlagKey): PlayerLayout => ({ ...layout, preset: "custom", [key]: !layout[key] });
