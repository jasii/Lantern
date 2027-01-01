import { api, getJson, sendJson } from "./api";
import type { Abilities, ModelList } from "./ai";
import type { DraftCover } from "./cardsCreate";
import type { Card } from "./types";

/** Image types the server accepts for art and icons. */
export const IMAGE_ACCEPT = "image/png,image/jpeg,image/webp";
export const MAX_ART_BYTES = 10 * 1024 * 1024;

/** Why this file can't be uploaded as art, or "" when it can. */
export function artProblem(file: { type: string; size: number }): string {
  if (!IMAGE_ACCEPT.split(",").includes(file.type)) return "Choose a PNG, JPEG or WebP picture.";
  if (file.size > MAX_ART_BYTES) return "That picture is over 10 MB.";
  return "";
}

/** Sends a file as multipart `file`; throws the server's message on failure. */
async function upload<T>(url: string, file: File): Promise<T> {
  const body = new FormData();
  body.append("file", file);
  const res = await api(url, { method: "PUT", body });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const detail = typeof data.detail === "string" ? data.detail : "";
    throw new Error(res.status === 413 ? "That picture is over 10 MB." : detail || "The picture could not be saved. Try again.");
  }
  return data as T;
}

const cardUrl = (slug: string) => `/api/admin/cards/${encodeURIComponent(slug)}`;
const collectionUrl = (key: string) => `/api/admin/collections/${encodeURIComponent(key)}/art`;

export const uploadCardArt = (slug: string, file: File) => upload<{ card: Card }>(`${cardUrl(slug)}/art`, file);
export const resetCardArt = (slug: string) => sendJson<{ card: Card }>(`${cardUrl(slug)}/art`, "DELETE", {});

export interface CollectionArt {
  key: string;
  coverUrl: string | null;
  thumbUrl?: string | null;
  customArt: boolean;
}

export const uploadCollectionArt = (key: string, file: File) => upload<CollectionArt>(collectionUrl(key), file);
export const resetCollectionArt = (key: string) => sendJson<CollectionArt>(collectionUrl(key), "DELETE", {});

const iconUrl = (slug: string, num: number) => `${cardUrl(slug)}/tracks/${num}/icon`;

export const setTrackIcon = (slug: string, num: number, iconId: string) => sendJson<{ card: Card }>(iconUrl(slug, num), "PUT", { iconId });
export const uploadTrackIcon = (slug: string, num: number, file: File) => upload<{ card: Card }>(iconUrl(slug, num), file);
export const clearTrackIcon = (slug: string, num: number) => sendJson<{ card: Card }>(iconUrl(slug, num), "DELETE", {});

export interface ImageSettings {
  provider: "" | "openai" | "gemini";
  model: string;
  defaultModel: string;
  style: string;
  defaultStyle: string;
  has_key: boolean;
  key_last4: string;
  uses_text_key: boolean;
  ready: boolean;
  /** What is wrong with the saved settings, or "". */
  problem?: string;
  /** After saving: why they could not be checked, or "". */
  note?: string;
  /** What the saved model can do. */
  abilities?: Abilities;
  providers: string[];
  defaultModels: Record<string, string>;
}

export const getImageSettings = () => getJson<ImageSettings>("/api/admin/ai/image-settings");

/** Makes one real picture with the saved settings, to see that they work. */
export const testImageSettings = () => sendJson<{ ok: boolean; message: string }>("/api/admin/ai/image-test", "POST", {});

export const getImageModels = () => getJson<ModelList>("/api/admin/ai/image-models");

export interface ImageSettingsChange {
  provider: string;
  model?: string;
  /** Null leaves the saved style as it is. */
  style?: string | null;
  api_key?: string | null;
  clear_key?: boolean;
}

export const saveImageSettings = (change: ImageSettingsChange) => sendJson<ImageSettings>("/api/admin/ai/image-settings", "PUT", change);

export interface ArtPreview {
  previewId: string;
  url: string;
}

const extraBody = (extra: string) => (extra.trim() ? { extra: extra.trim().slice(0, 500) } : {});

export const generateCardArt = (slug: string, extra = "") => sendJson<ArtPreview>(`${cardUrl(slug)}/art/generate`, "POST", extraBody(extra));
export const applyCardArt = (slug: string, previewId: string) => sendJson<{ card: Card }>(`${cardUrl(slug)}/art/apply`, "POST", { previewId });
export const generateCollectionArt = (key: string, extra = "") => sendJson<ArtPreview>(`${collectionUrl(key)}/generate`, "POST", extraBody(extra));
export const applyCollectionArt = (key: string, previewId: string) => sendJson<CollectionArt>(`${collectionUrl(key)}/apply`, "POST", { previewId });

const draftCoverUrl = (draftId: string) => `/api/admin/cards/drafts/${encodeURIComponent(draftId)}/cover`;
/** The words a draft's cover picture is made from. */
export interface CoverWords {
  title: string;
  author: string;
  description: string;
  category: string;
  language: string;
}
export const generateDraftCover = (draftId: string, { title, author, description, category, language }: CoverWords, extra = "") =>
  sendJson<ArtPreview>(`${draftCoverUrl(draftId)}/generate`, "POST", { title, author, description, category, language, ...extraBody(extra) });
export const applyDraftCover = (draftId: string, previewId: string) => sendJson<{ cover: DraftCover }>(`${draftCoverUrl(draftId)}/ai`, "POST", { previewId });
