import { usePlayer } from "./PlayerContext";

/** Shown when the current track failed to load. Renders nothing otherwise. */
export function PlaybackError({ compact = false }: { compact?: boolean }) {
  const { status, retry, refusal } = usePlayer();
  if (refusal) {
    return (
      <div className={`playback-error${compact ? " compact" : ""}`} role="alert">
        <span>{refusal}</span>
      </div>
    );
  }
  if (status !== "error") return null;
  return (
    <div className={`playback-error${compact ? " compact" : ""}`} role="alert">
      <span>This story didn&apos;t load. Try again?</span>
      <button type="button" className="retry-btn" onClick={retry}>
        Retry
      </button>
    </div>
  );
}
