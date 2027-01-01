const KEY = "lantern_device_id";

export const newId = (): string =>
  typeof crypto !== "undefined" && "randomUUID" in crypto
    ? crypto.randomUUID()
    : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;

/** A stable id for this browser, sent with offline sync so events from two devices are never mixed up. */
export function deviceId(): string {
  try {
    let id = localStorage.getItem(KEY);
    if (!id) {
      id = `web-${newId()}`;
      localStorage.setItem(KEY, id);
    }
    return id;
  } catch {
    return "web-unknown";
  }
}
