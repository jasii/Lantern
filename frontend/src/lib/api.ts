import { isNetworkError, reportUnreachable, safeFetch } from "../offline/reachability";

let onUnauthorized = () => {};

/** Called whenever the server says the session is over. */
export function setUnauthorizedHandler(handler: () => void) {
  onUnauthorized = handler;
}

/** Asks the server for one track per chapter on books that are a single file with chapters. */
export const FEATURES_HEADER = "X-Lantern-Features";
export const FEATURES = "chapters";

/** Request headers with the features this app understands added to any the caller set. */
export function withFeatures(headers?: HeadersInit): Headers {
  const merged = new Headers(headers);
  merged.set(FEATURES_HEADER, FEATURES);
  return merged;
}

export async function api(url: string, opts: RequestInit = {}): Promise<Response> {
  let res: Response;
  try {
    res = await safeFetch(url, { credentials: "same-origin", ...opts, headers: withFeatures(opts.headers) });
  } catch (err) {
    if (isNetworkError(err)) reportUnreachable(true);
    throw err;
  }
  reportUnreachable(false);
  if (res.status === 401) {
    onUnauthorized();
    throw new Error("Unauthorized");
  }
  return res;
}

export const jsonBody = (method: string, body: unknown): RequestInit => ({
  method,
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify(body),
});

/** A plain sentence for a failed request: the server's own message when it sent one, else one for the status. */
export function httpErrorMessage(status: number, data?: unknown): string {
  const detail = (data as { detail?: unknown } | null)?.detail;
  if (typeof detail === "string" && detail.trim()) return detail;
  if (status === 403) return "You don't have permission to do that.";
  if (status === 404) return "That could not be found. It may have been removed.";
  if (status === 408 || status === 504) return "Lantern took too long to answer. Try again.";
  if (status === 413) return "That is too large to send.";
  if (status === 422 || status === 400) return "Something in that was not right. Check it and try again.";
  if (status === 429) return "Too many tries. Wait a moment and try again.";
  if (status >= 500) return "Lantern ran into a problem. Try again in a moment.";
  return "Something went wrong. Try again.";
}

/** Fetches JSON and throws the server's message on failure. */
export async function getJson<T>(url: string, opts?: RequestInit): Promise<T> {
  const res = await api(url, opts);
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(httpErrorMessage(res.status, data));
  return data as T;
}

export const sendJson = <T = unknown>(url: string, method: string, body: unknown) =>
  getJson<T>(url, jsonBody(method, body));
