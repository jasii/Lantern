import { Switch } from "../cards/bits";
import { applyPreset, FLAG_KEYS, FLAG_LABELS, PRESET_LABELS, PRESET_NAMES, toggleFlag, type FlagKey, type PlayerLayout } from "../lib/playerLayout";
import { PlayerPreview } from "./PlayerPreview";

interface Props {
  layout: PlayerLayout;
  onChange: (next: PlayerLayout) => void;
  /** The controls this layout is for, in the hint line ("Shown on {who}'s player"). */
  who?: string;
}

/** Preset chips, then a preview and one switch per control. Flipping a switch moves the layout to Custom. */
export function PlayerLayoutEditor({ layout, onChange, who }: Props) {
  return (
    <div className="pl-editor">
      <div className="pl-presets" role="group" aria-label="Layout preset">
        {PRESET_NAMES.map((name) => {
          const selected = layout.preset === name;
          return (
            <button
              key={name}
              type="button"
              className={`pl-chip${selected ? " selected" : ""}`}
              aria-pressed={selected}
              onClick={() => onChange(name === "custom" ? { ...layout, preset: "custom" } : applyPreset(name))}
            >
              <span className="pl-chip-name">{selected ? "✓ " : ""}{PRESET_LABELS[name].name}</span>
              <span className="pl-chip-hint">{PRESET_LABELS[name].hint}</span>
            </button>
          );
        })}
      </div>
      <div className="pl-body">
        <div className="pl-body-in">
          <PlayerPreview layout={layout} />
          <div className="pl-switches">
            {FLAG_KEYS.map((key: FlagKey) => (
              <Switch
                key={key}
                checked={layout[key]}
                label={FLAG_LABELS[key].label}
                hint={FLAG_LABELS[key].hint}
                onChange={() => onChange(toggleFlag(layout, key))}
              />
            ))}
          </div>
        </div>
      </div>
      <span className="summary-hint">
        Play, pause and the title always show.{who ? ` This is the player ${who} sees.` : ""}
      </span>
    </div>
  );
}
