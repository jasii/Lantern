import { useRef, useState } from "react";
import { useDismiss } from "../lib/useDismiss";
import { usePlayer } from "./PlayerContext";
import { formatSpeed, hasSpeedControl, MAX_SPEED, MIN_SPEED, PRESET_SPEEDS, snapSpeed, SPEED_STEP } from "./speed";

export function SpeedMenu() {
  const { card, speed, setSpeed } = usePlayer();
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  useDismiss(root, open, () => setOpen(false));
  if (!hasSpeedControl(card)) return null;

  return (
    <div className="speed-wrap" ref={root}>
      <button type="button" className="chip-btn speed-btn" aria-haspopup="dialog" aria-expanded={open} onClick={() => setOpen(!open)}>
        <small>Speed</small> {formatSpeed(speed)}
      </button>
      {open && (
        <div className="speed-menu" role="dialog" aria-label="Playback speed">
          <div className="speed-readout" aria-live="polite">{formatSpeed(speed)}</div>
          <input
            type="range"
            className="speed-slider"
            aria-label="Playback speed"
            aria-valuetext={formatSpeed(speed)}
            min={MIN_SPEED}
            max={MAX_SPEED}
            step={SPEED_STEP}
            value={speed}
            onChange={(e) => setSpeed(snapSpeed(parseFloat(e.target.value)))}
          />
          <div className="speed-presets" role="group" aria-label="Speed presets">
            {PRESET_SPEEDS.map((s) => (
              <button key={s} type="button" aria-pressed={s === speed} className={`chip-btn${s === speed ? " active" : ""}`} onClick={() => setSpeed(s)}>
                {formatSpeed(s)}
              </button>
            ))}
          </div>
          <button type="button" className="chip-btn speed-reset" disabled={speed === 1} onClick={() => setSpeed(1)}>
            Reset to 1x
          </button>
        </div>
      )}
    </div>
  );
}
