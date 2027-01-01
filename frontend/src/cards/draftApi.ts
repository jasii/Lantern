import { api, getJson, jsonBody, sendJson } from "../lib/api";
import { errorDetail, readDraftReply, uploadProblem, type DraftReply } from "../lib/cardsCreate";
import { readPlanReply, type Plan } from "../lib/cardSplit";

export const DRAFTS = "/api/admin/cards/drafts";

export interface Sending {
  done: Promise<DraftReply>;
  abort: () => void;
}

/**
 * Sends one file (an audio file or a .zip) into a new draft, or into `draftId`. XMLHttpRequest, because fetch cannot
 * report how much was sent. Rejects with a message that names the file.
 */
export function sendAudio(file: File, draftId: string, onProgress: (sent: number, total: number) => void): Sending {
  const xhr = new XMLHttpRequest();
  const done = new Promise<DraftReply>((resolve, reject) => {
    const form = new FormData();
    form.append("files", file);
    xhr.open("POST", draftId ? `${DRAFTS}/${encodeURIComponent(draftId)}/files` : DRAFTS);
    xhr.withCredentials = true;
    xhr.upload.onprogress = (e) => e.lengthComputable && onProgress(e.loaded, e.total);
    xhr.onload = () => {
      let body: unknown = null;
      try {
        body = JSON.parse(xhr.responseText);
      } catch {
        // not JSON: the status says enough
      }
      const reply = xhr.status < 300 ? readDraftReply(body) : null;
      if (reply) return resolve(reply);
      reject(Object.assign(new Error(uploadProblem(file.name, xhr.status < 300 ? 500 : xhr.status, errorDetail(body))), { status: xhr.status }));
    };
    xhr.onerror = () => reject(new Error(uploadProblem(file.name, 0)));
    xhr.onabort = () => reject(new Error("cancelled"));
    xhr.send(form);
  });
  return { done, abort: () => xhr.abort() };
}

/** Puts a picture on the draft as its cover. Throws the server's message (422 not a picture, 413 too large). */
export async function sendCover(draftId: string, file: File): Promise<void> {
  const body = new FormData();
  body.append("file", file);
  const res = await api(`${DRAFTS}/${encodeURIComponent(draftId)}/cover`, { method: "POST", body });
  if (res.ok) return;
  const data = await res.json().catch(() => ({}));
  throw new Error(res.status === 413 ? "That picture is over 10 MB." : errorDetail(data) || "The picture could not be saved. Try again.");
}

export const coverUrl = (draftId: string, version: number) => `${DRAFTS}/${encodeURIComponent(draftId)}/cover?v=${version}`;

export async function deleteDraft(draftId: string): Promise<void> {
  const res = await api(`${DRAFTS}/${encodeURIComponent(draftId)}`, { method: "DELETE" });
  // Already gone is as good as deleted.
  if (!res.ok && res.status !== 404) throw new Error("The audio could not be removed from the server. Try again.");
}

export const startMake = (draftId: string, body: unknown) => sendJson<{ jobId: string }>(`${DRAFTS}/${encodeURIComponent(draftId)}/make`, "POST", body);

const draftUrl = (draftId: string) => `${DRAFTS}/${encodeURIComponent(draftId)}`;
const trackUrl = (draftId: string, trackId: string) => `${draftUrl(draftId)}/tracks/${encodeURIComponent(trackId)}`;

/** The uploaded file itself, to listen to. */
export const audioUrl = (draftId: string, trackId: string) => `${trackUrl(draftId, trackId)}/audio`;

export type Strength = "low" | "medium" | "high";

export interface Pauses {
  state: "none" | "running" | "done" | "error";
  message?: string | null;
  options?: Record<Strength, { title: string; start: number; end: number }[]>;
}

/** Starts listening for pauses; asking again changes nothing. */
export const startPauses = (draftId: string, trackId: string) => sendJson<Pauses>(`${trackUrl(draftId, trackId)}/pauses`, "POST", {});
export const readPauses = (draftId: string, trackId: string) => getJson<Pauses>(`${trackUrl(draftId, trackId)}/pauses`);

/** Saves a person's split marks and returns the draft; an empty list puts the file's own chapters back. */
export const saveMarks = (draftId: string, trackId: string, marks: readonly { title: string; start: number }[]) =>
  sendJson<DraftReply>(`${trackUrl(draftId, trackId)}/marks`, "PUT", { marks });

/** Exactly the tracks the make job would write. */
export const readPlan = (draftId: string, body: unknown) => sendJson<Plan>(`${draftUrl(draftId)}/plan`, "POST", body).then(readPlanReply);

/** A name for one stretch of a file, from listening to it; "" when nothing usable is said. The server admin only. */
export const nameTrack = (draftId: string, trackId: string, at: { start: number; end: number }, signal: AbortSignal) =>
  getJson<{ title: string }>(`${trackUrl(draftId, trackId)}/name`, { ...jsonBody("POST", { start: at.start, end: at.end }), signal });

/** One draft for each file of this one; the server admin only. */
export const separateDraft = (draftId: string, autoIcons = false) => sendJson<{ drafts: string[] }>(`${draftUrl(draftId)}/separate`, "POST", autoIcons ? { autoIcons } : {});
