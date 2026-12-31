import { networkMessage } from "../offline/reachability";
export interface UploadResult {
  filename: string;
  ok?: boolean;
  skipped?: boolean;
  title?: string;
  matchedBy?: string;
  cardId?: string;
  existingArchive?: string;
  slug?: string | null;
  error?: string;
}

/** One line in the results list. `slug` is set when there is a card to open. */
export interface Outcome {
  filename: string;
  status: "added" | "skipped" | "failed";
  message: string;
  slug?: string;
}

/** Turns a server or network error into something a parent can act on. */
export function plainError(raw?: string): string {
  const text = (raw || "").trim();
  if (!text) return "Something went wrong. Try again.";
  if (/only \.7z/i.test(text)) return "That isn't a card file. Card files end in .7z.";
  if (/invalid or corrupted/i.test(text)) return "This card file looks damaged. Try downloading or exporting it again.";
  if (/network|failed to fetch/i.test(text)) return networkMessage();
  if (/HTTP 413|too large/i.test(text)) return "This file is too big to upload.";
  if (/HTTP 40[13]/i.test(text)) return "You need to sign in as a parent to add cards.";
  if (/HTTP 5\d\d/i.test(text)) return "The server had a problem. Try again in a moment.";
  return text;
}

export function describe(r: UploadResult): Outcome {
  const slug = r.slug || undefined;
  if (r.skipped) {
    return { filename: r.filename, status: "skipped", message: `Already in the library as "${r.title}".`, slug };
  }
  if (r.ok) return { filename: r.filename, status: "added", message: `Added "${r.title}".`, slug };
  return { filename: r.filename, status: "failed", message: plainError(r.error) };
}

/** Uploads one archive. XMLHttpRequest, because fetch cannot report upload progress. */
export function sendArchive(file: File, onProgress: (sent: number, total: number) => void): Promise<Outcome[]> {
  return new Promise((resolve) => {
    const form = new FormData();
    form.append("files", file);
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "/api/admin/archives/upload");
    xhr.withCredentials = true;
    xhr.upload.onprogress = (e) => e.lengthComputable && onProgress(e.loaded, e.total);
    xhr.onload = () => {
      try {
        const data = JSON.parse(xhr.responseText);
        if (xhr.status >= 400) throw new Error(data.detail || `HTTP ${xhr.status}`);
        resolve((data.results || []).map(describe));
      } catch (err) {
        resolve([{ filename: file.name, status: "failed", message: plainError((err as Error).message || "Upload failed") }]);
      }
    };
    xhr.onerror = () => resolve([{ filename: file.name, status: "failed", message: plainError("Network error") }]);
    xhr.send(form);
  });
}
