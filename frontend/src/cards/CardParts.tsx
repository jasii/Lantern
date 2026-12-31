import { durationText, trackCount } from "../lib/cardsCreate";

interface BarProps {
  count: number;
  seconds: number;
  /** Why the button is off or the make failed, or "". */
  why: string;
  failed: boolean;
  disabled: boolean;
  starting: boolean;
  onMake: () => void;
}

/** The bar that stays at the bottom: how many tracks, how long, and "Make card". */
export function MakeBar({ count, seconds, why, failed, disabled, starting, onMake }: BarProps) {
  return (
    <div className="cc-bar" role="region" aria-label="Make the card">
      <div className="cc-bar-info" role="status">
        <strong>{trackCount(count)}</strong>
        <span>{count ? durationText(seconds) : "No audio yet"}</span>
      </div>
      <div className="cc-bar-act">
        {why && <p id="cc-make-why" className={failed ? "form-error" : "cc-hint"} role={failed ? "alert" : undefined}>{why}</p>}
        <button type="button" className="primary-btn" disabled={disabled || starting} aria-describedby={why ? "cc-make-why" : undefined} onClick={onMake}>
          {starting ? "Starting…" : "Make card"}
        </button>
      </div>
    </div>
  );
}
