import { useSyncExternalStore } from "react";

/*
 * Whether the server can be reached. The browser's own flag says when the network is off; a failed request
 * covers the rest (a Wi-Fi with no internet, the server down).
 */

let unreachable = false;
const listeners = new Set<() => void>();

const emit = () => listeners.forEach((l) => l());

// The browser says the network is back: ask again rather than trusting an old failure.
if (typeof window !== "undefined") {
  window.addEventListener("online", () => {
    unreachable = false;
    emit();
  });
}

/** Called by the code that talks to the server: `true` after a network failure, `false` after any answer. */
export function reportUnreachable(value: boolean) {
  if (unreachable === value) return;
  unreachable = value;
  emit();
}

export const isOffline = (): boolean => (typeof navigator !== "undefined" && navigator.onLine === false) || unreachable;

function subscribe(listener: () => void) {
  listeners.add(listener);
  window.addEventListener("online", listener);
  window.addEventListener("offline", listener);
  return () => {
    listeners.delete(listener);
    window.removeEventListener("online", listener);
    window.removeEventListener("offline", listener);
  };
}

/** True while there is no way to reach the server. */
export const useIsOffline = (): boolean => useSyncExternalStore(subscribe, isOffline, () => false);

export const OFFLINE_MESSAGE = "You're offline. Connect to the internet and try again.";
export const UNREACHABLE_MESSAGE = "Can't reach Lantern. Check your connection and try again.";

/** The sentence for a request that never got an answer: the device being offline, or Lantern not answering. */
export const networkMessage = (): string =>
  typeof navigator !== "undefined" && navigator.onLine === false ? OFFLINE_MESSAGE : UNREACHABLE_MESSAGE;

/** What a person sees when a request fails before any answer comes back. */
export class NetworkError extends Error {
  constructor() {
    super(networkMessage());
    this.name = "NetworkError";
  }
}

/** A request that failed before any answer came back (not an HTTP error). */
export const isNetworkError = (err: unknown): boolean => err instanceof NetworkError || err instanceof TypeError;

/** `fetch` that turns a network failure into a NetworkError with a plain message; aborts pass through untouched. */
export async function safeFetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
  try {
    return await fetch(input, init);
  } catch (err) {
    if (err instanceof DOMException && err.name === "AbortError") throw err;
    if (err instanceof TypeError) throw new NetworkError();
    throw err;
  }
}
