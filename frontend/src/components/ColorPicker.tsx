import { useId, useState, type CSSProperties } from "react";
import { hexToHsl, hslToHex, type Hsl } from "../lib/color";
import { CheckIcon } from "./Icons";

/** Strong colours, in rainbow order: a white letter reads on all of them. */
export const SWATCHES: [string, string][] = [
  ["Red", "#d6303a"],
  ["Orange", "#e8590c"],
  ["Gold", "#b7791f"],
  ["Green", "#2f8a40"],
  ["Teal", "#0c8599"],
  ["Blue", "#1971c2"],
  ["Indigo", "#364fc7"],
  ["Purple", "#7048e8"],
  ["Plum", "#9c36b5"],
  ["Pink", "#c2255c"],
  ["Brown", "#8a5a3c"],
];

// Lighter than this, a white letter is lost; darker, every hue looks black.
const LIGHT_MIN = 20;
const LIGHT_MAX = 60;

interface Props {
  /** The chosen #rrggbb, or "" for the automatic colour. */
  value: string;
  /** The colour shown while none is chosen. */
  automatic: string;
  onChange: (hex: string) => void;
}

/** A row of colours to tap, and sliders for any other. */
export function ColorPicker({ value, automatic, onChange }: Props) {
  const panel = useId();
  const [mixing, setMixing] = useState(false);
  const [mixed, setMixed] = useState<Hsl | null>(null);
  const chosen = value.toLowerCase();
  const custom = !!chosen && !SWATCHES.some(([, hex]) => hex === chosen);

  // The sliders keep their own place, because a hex value can't hold it exactly. A colour picked elsewhere moves them.
  const shown = chosen || automatic;
  const hsl = mixed && hslToHex(mixed) === shown ? mixed : hexToHsl(shown);
  const mix = (change: Partial<Hsl>) => {
    // On a near-gray, moving the hue would change nothing to see.
    const next = { ...hsl, s: Math.max(hsl.s, 45), l: Math.min(LIGHT_MAX, Math.max(LIGHT_MIN, hsl.l)), ...change };
    setMixed(next);
    onChange(hslToHex(next));
  };
  const track = (stops: string[]) => ({ "--track": `linear-gradient(to right, ${stops.join(", ")})`, "--thumb": shown }) as CSSProperties;

  return (
    <div className="color-picker">
      <div className="swatches" role="group" aria-label="Color">
        {SWATCHES.map(([name, hex]) => (
          <button key={hex} type="button" className="swatch" aria-label={name} title={name} aria-pressed={chosen === hex} onClick={() => onChange(hex)}>
            <span style={{ background: hex }}>{chosen === hex && <CheckIcon />}</span>
          </button>
        ))}
        <button
          type="button"
          className={`swatch swatch-custom${custom ? " on" : ""}`}
          aria-label={custom ? "Custom color, chosen" : "Custom color"}
          title="Custom color"
          aria-expanded={mixing}
          aria-controls={mixing ? panel : undefined}
          onClick={() => setMixing(!mixing)}
        >
          <span><i style={custom ? { background: chosen } : undefined}>{custom && <CheckIcon />}</i></span>
        </button>
      </div>
      {mixing && (
        <div className="color-mix" id={panel}>
          <label>
            <span>Hue</span>
            <input type="range" min={0} max={359} value={hsl.h} style={track([0, 60, 120, 180, 240, 300, 359].map((h) => hslToHex({ h, s: 80, l: 50 })))} onChange={(e) => mix({ h: Number(e.target.value) })} />
          </label>
          <label>
            <span>Shade</span>
            <input type="range" min={LIGHT_MIN} max={LIGHT_MAX} value={hsl.l} style={track([LIGHT_MIN, 40, LIGHT_MAX].map((l) => hslToHex({ h: hsl.h, s: Math.max(hsl.s, 45), l })))} onChange={(e) => mix({ l: Number(e.target.value) })} />
          </label>
        </div>
      )}
      {value ? (
        <button type="button" className="adm-link color-auto" onClick={() => onChange("")}>Use the automatic color</button>
      ) : (
        <span className="summary-hint">Picked automatically until you choose one.</span>
      )}
    </div>
  );
}
