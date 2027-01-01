import { getJson } from "./api";

export type AiFeature = "text" | "pictures" | "naming";
/** The part of Admin > System that sets something up, as it is in the address. */
export type AiSection = "ai" | "pictures";

export interface FeatureStatus {
  ready: boolean;
  /** What is wrong with the saved settings; "" when nothing is set up yet. */
  problem: string;
  setup: "text" | "pictures";
}
export type AiStatus = Record<AiFeature, FeatureStatus>;

export const fetchAiStatus = () => getJson<AiStatus>("/api/admin/ai/status");

/** What a model can do; null when there is no way to know. */
export interface Abilities {
  text: boolean | null;
  pictures: boolean | null;
  listens: boolean | null;
}
export interface ModelList {
  models: string[];
  details?: ({ id: string } & Abilities)[];
  error?: string;
}

export interface Ai {
  /** "none": not for this person, so nothing is shown. "off": it can be set up. */
  state: "none" | "loading" | "off" | "ready";
  problem: string;
  section: AiSection;
}

/** How a feature stands for this person. `status` is null while it loads and "unknown" when it could not be asked. */
export function aiFor(feature: AiFeature, admin: boolean, status: AiStatus | null | "unknown"): Ai {
  const plain = { problem: "", section: "ai" as const };
  if (!admin) return { state: "none", ...plain };
  if (status === null) return { state: "loading", ...plain };
  // The server still says no in words when it isn't set up.
  if (status === "unknown") return { state: "ready", ...plain };
  const { ready, problem, setup } = status[feature];
  return { state: ready ? "ready" : "off", problem: ready ? "" : problem, section: setup === "pictures" ? "pictures" : "ai" };
}

/** What a text model is good for here, or "" when that is unknown. Only OpenAI and Gemini are sent audio. */
export function textModelNote(provider: string, can: Abilities | undefined): string {
  if (!can || can.text === null) return "";
  if (!can.text) return "This model can't answer in text. Choose another one.";
  const names = can.listens && (provider === "openai" || provider === "gemini");
  return names ? "Can suggest collections and card details, and name tracks from the audio." : "Can suggest collections and card details. Can't name tracks from the audio.";
}

export function pictureModelNote(can: Abilities | undefined): string {
  if (!can || can.pictures === null) return "";
  return can.pictures ? "Can make pictures." : "This model can't make pictures. Choose another one.";
}

/** The line after saving. A problem is told in full above the form; a note only says it couldn't be checked. */
export const savedText = ({ problem, note }: { problem?: string; note?: string }) => (problem ? "Saved, but it won't work yet." : note ? `Saved. ${note}` : "Saved.");
