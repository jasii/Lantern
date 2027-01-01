import { CAST_MODES, NO_DEVICES_HINT, toggleDevice, type CastDevice, type CastMode } from "../lib/cast";

interface Props {
  mode: CastMode;
  onMode: (mode: CastMode) => void;
  devices: CastDevice[];
  chosen: string[];
  onChosen: (ids: string[]) => void;
  /** The family's device list could not be read, so only the mode is shown. */
  devicesUnavailable?: boolean;
  /** Makes the radio names unique when more than one is on the page. */
  name?: string;
}

/** A child's casting choice: Off, only the devices the family has added and ticked, or any device. */
export function CastingFields({ mode, onMode, devices, chosen, onChosen, devicesUnavailable = false, name = "cast-mode" }: Props) {
  return (
    <fieldset className="adm-rules">
      <legend>Casting</legend>
      <div role="radiogroup" aria-label="Casting to speakers and TVs" className="adm-rules-col">
        {CAST_MODES.map((m) => (
          <label key={m.value} className="adm-check">
            <input type="radio" name={name} value={m.value} checked={mode === m.value} onChange={() => onMode(m.value)} />
            <span>{m.label}</span>
          </label>
        ))}
      </div>
      {mode === "chosen" &&
        (devices.length > 0 ? (
          <div role="group" aria-label="Devices they may cast to" className="adm-rules-col">
            {devices.map((d) => (
              <label key={d.deviceId} className="adm-check">
                <input type="checkbox" checked={chosen.includes(d.deviceId)} onChange={(e) => onChosen(toggleDevice(chosen, d.deviceId, e.target.checked))} />
                <span>{d.name}</span>
              </label>
            ))}
          </div>
        ) : (
          <span className="summary-hint">{devicesUnavailable ? "The device list could not be loaded." : NO_DEVICES_HINT}</span>
        ))}
      <span className="summary-hint">
        {mode === "off" && "They can't play to speakers or TVs."}
        {mode === "chosen" && "They can only play to the devices you tick."}
        {mode === "any" && "They can play to any speaker or TV they find."}
      </span>
    </fieldset>
  );
}
