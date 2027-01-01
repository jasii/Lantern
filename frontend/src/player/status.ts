export type PlayerStatus = "idle" | "loading" | "playing" | "paused" | "error";

/** A rejected play() is a blocked or interrupted start (not an error) or a track that can't load. */
export function statusAfterPlayRejection(err: unknown): PlayerStatus {
  const name = (err as { name?: string } | null)?.name;
  return name === "NotAllowedError" || name === "AbortError" ? "paused" : "error";
}
