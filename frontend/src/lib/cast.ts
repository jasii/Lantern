import { addToList, removeFromList } from "./households";

/** How a child may cast to speakers and TVs. Off until a parent changes it. */
export type CastMode = "off" | "chosen" | "any";

/** A cast device the family has added, from GET /api/cast/devices. */
export interface CastDevice {
  deviceId: string;
  name: string;
}

/** GET /api/cast/devices, as an adult sees it. */
export interface CastDevices {
  adult: boolean;
  castMode: CastMode;
  devices: CastDevice[];
  maxDevices: number;
}

export const CAST_MODES: { value: CastMode; label: string }[] = [
  { value: "off", label: "Off" },
  { value: "chosen", label: "Only chosen devices" },
  { value: "any", label: "Any device" },
];

export const NO_DEVICES_HINT = "Add devices from the Lantern app on a phone at home.";

/** The mode from a saved value; anything unknown (an older server) is off. */
export const castModeOf = (value: unknown): CastMode => (value === "chosen" || value === "any" ? value : "off");

/** Tick or untick one device in the chosen list. */
export const toggleDevice = (chosen: readonly string[], deviceId: string, on: boolean): string[] =>
  on ? addToList(chosen, deviceId) : removeFromList(chosen, deviceId);

/** The chosen devices that are still on the family list, in the list's order. The server refuses an unknown one. */
export const knownChosen = (chosen: readonly string[], devices: readonly CastDevice[]): string[] =>
  devices.map((d) => d.deviceId).filter((id) => chosen.includes(id));
