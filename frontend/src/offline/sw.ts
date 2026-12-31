/** The page's side of the service worker (`public/sw.js`). */

const supported = () => typeof navigator !== "undefined" && "serviceWorker" in navigator;

const ACK_WAIT_MS = 1500;

/** Sends a message and waits for the worker's answer, or a short while at most. Never rejects. */
async function post(message: Record<string, unknown>): Promise<void> {
  // Without a controlling worker there is nothing to wait for: it has no data of anyone's yet.
  const worker = supported() ? navigator.serviceWorker.controller : null;
  if (!worker) return;
  await new Promise<void>((resolve) => {
    const timer = window.setTimeout(resolve, ACK_WAIT_MS);
    try {
      const channel = new MessageChannel();
      channel.port1.onmessage = () => {
        window.clearTimeout(timer);
        resolve();
      };
      worker.postMessage(message, [channel.port2]);
    } catch {
      window.clearTimeout(timer);
      resolve(); // the app works without the worker
    }
  });
}

/** Registers the worker in a production build; the dev server has no worker. */
export function registerServiceWorker() {
  if (!supported() || !import.meta.env.PROD) return;
  window.addEventListener("load", () => {
    navigator.serviceWorker.register("/sw.js", { scope: "/" }).catch(() => {});
  });
}

/** Tells the worker whose data it is caching, so one person's library is never shown to another. */
export const tellUser = (id: string): Promise<void> => post({ type: "user", id });

/** After sign-out: the worker drops that person's cached library and covers. Saved books stay. */
export const tellSignedOut = (id: string): Promise<void> => post({ type: "signed-out", id });
