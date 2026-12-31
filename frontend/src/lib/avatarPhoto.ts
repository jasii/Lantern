import { api } from "./api";

export const AVATAR_TYPES = ["image/jpeg", "image/png", "image/webp"];
export const AVATAR_ACCEPT = AVATAR_TYPES.join(",");
export const AVATAR_MAX_BYTES = 5 * 1024 * 1024;

/** Why a picked file can't be a profile photo, or null when it can. */
export function avatarPhotoProblem(file: { type: string; size: number }): string | null {
  if (!AVATAR_TYPES.includes(file.type)) return "Pick a JPEG, PNG or WebP picture.";
  if (file.size > AVATAR_MAX_BYTES) return "That picture is over 5 MB. Pick a smaller one.";
  if (file.size === 0) return "That file is empty.";
  return null;
}

async function result(res: Response): Promise<string | null> {
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(typeof data.detail === "string" ? data.detail : "Couldn't save the photo. Try again.");
  return typeof data.avatarUrl === "string" ? data.avatarUrl : null;
}

/** Uploads a photo and returns the new avatarUrl (cache-busted by the server). */
export async function uploadAvatarPhoto(url: string, file: File): Promise<string | null> {
  const body = new FormData();
  body.append("file", file);
  return result(await api(url, { method: "PUT", body }));
}

/** Removes the photo; returns the avatarUrl, which is null afterwards. */
export async function deleteAvatarPhoto(url: string): Promise<string | null> {
  return result(await api(url, { method: "DELETE" }));
}

export const MY_AVATAR_PHOTO_URL = "/api/me/avatar-photo";
/** Any account's photo, for the server admin. */
export const accountAvatarPhotoUrl = (id: string) => `/api/admin/users/${id}/avatar-photo`;
export const childAvatarPhotoUrl = (id: string) => `/api/household/children/${id}/avatar-photo`;
