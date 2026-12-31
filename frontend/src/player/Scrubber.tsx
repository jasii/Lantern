import { useState } from "react";
import { formatTime } from "../lib/format";
import { usePlayer } from "./PlayerContext";
import { useAudioTime } from "./useAudioTime";

export function Scrubber({ readOnly = false }: { readOnly?: boolean }) {
  const { audio, card, index, startAt, seek: seekTo } = usePlayer();
  const track = card?.tracks[index];
  const { time, duration, ready } = useAudioTime(audio, track);
  const [dragging, setDragging] = useState<number | null>(null);

  const length = duration || track?.duration || 0;
  // Before the audio has loaded, show where it is going to start.
  const position = dragging ?? (ready && duration ? time : startAt);

  const seek = () => {
    if (dragging === null) return;
    seekTo(dragging);
    setDragging(null);
  };

  return (
    <div className="scrubber-wrap">
      <span className="time-label">{formatTime(position)}</span>
      <input
        type="range"
        min={0}
        max={length || 100}
        step={0.1}
        value={position}
        aria-label={readOnly ? "Playback position" : "Seek audio position"}
        disabled={readOnly}
        className={`seek-slider${readOnly ? " seek-readonly" : ""}`}
        onChange={(e) => setDragging(Number(e.target.value))}
        onPointerUp={seek}
        onPointerCancel={seek}
        onKeyUp={seek}
        onBlur={seek}
      />
      <span className="time-label">{formatTime(length)}</span>
    </div>
  );
}
