import { useRef, useState } from "react";
import { formatLeft, SLEEP_MINUTES, type SleepChoice } from "../lib/sleepTimer";
import { useDismiss } from "../lib/useDismiss";
import { usePlayer } from "./PlayerContext";

function MoonIcon() {
  return (
    <svg viewBox="0 0 24 24" width="20" height="20" fill="currentColor" aria-hidden="true">
      <path d="M21 14.5A9 9 0 0 1 9.5 3a9 9 0 1 0 11.5 11.5z" />
    </svg>
  );
}

/** `compact` is the mini player's moon chip: an icon, plus the time left while the timer runs. */
export function SleepMenu({ compact = false }: { compact?: boolean }) {
  const { sleep, startSleep, cancelSleep } = usePlayer();
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  useDismiss(root, open, () => setOpen(false));

  const choose = (choice: SleepChoice) => {
    startSleep(choice);
    setOpen(false);
  };
  const left = sleep ? formatLeft(sleep.secondsLeft * 1000) : "";

  return (
    <div className={`speed-wrap sleep-wrap${compact ? " compact" : ""}`} ref={root}>
      <button
        type="button"
        className={`chip-btn sleep-btn${sleep ? " active" : ""}`}
        aria-haspopup="true"
        aria-expanded={open}
        aria-label={compact ? (sleep ? `Bedtime timer, ${left} left` : "Bedtime timer") : undefined}
        onClick={() => setOpen(!open)}
      >
        {compact ? (
          <>
            <MoonIcon />
            {sleep && <span>{left}</span>}
          </>
        ) : (
          <>
            <small>Bedtime</small> {sleep ? left : "Off"}
          </>
        )}
      </button>
      {open && (
        <div className="speed-menu sleep-menu" role="menu">
          {SLEEP_MINUTES.map((m) => (
            <button key={m} type="button" role="menuitemradio" aria-checked={sleep?.choice === m} className={`chip-btn${sleep?.choice === m ? " active" : ""}`} onClick={() => choose(m)}>
              {m} minutes
            </button>
          ))}
          <button type="button" role="menuitemradio" aria-checked={sleep?.choice === "story"} className={`chip-btn${sleep?.choice === "story" ? " active" : ""}`} onClick={() => choose("story")}>
            End of story
          </button>
          {sleep && (
            <button
              type="button"
              role="menuitem"
              className="chip-btn"
              onClick={() => {
                cancelSleep();
                setOpen(false);
              }}
            >
              Turn off
            </button>
          )}
        </div>
      )}
    </div>
  );
}
