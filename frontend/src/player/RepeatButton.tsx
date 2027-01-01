import { RepeatIcon, RepeatOneIcon } from "../components/Icons";
import { usePlayer } from "./PlayerContext";
import { repeatDescription, repeatLabel } from "./repeat";

export function RepeatButton() {
  const { repeat, cycleRepeat } = usePlayer();
  const on = repeat !== "off";
  return (
    <button
      type="button"
      className={`chip-btn repeat-btn${on ? " active" : ""}`}
      aria-label={repeatDescription(repeat)}
      title={repeatDescription(repeat)}
      onClick={cycleRepeat}
    >
      {repeat === "track" ? <RepeatOneIcon /> : <RepeatIcon />}
      <span aria-hidden="true">{repeatLabel(repeat)}</span>
    </button>
  );
}
