import { AUTO_HINT, AUTO_LABEL } from "../lib/podcasts";
import { Switch } from "./bits";

interface Props {
  checked: boolean;
  auto: boolean;
  splitting: boolean;
  onChange: (checked: boolean) => void;
  onAuto: (auto: boolean) => void;
}

/** "Refresh this card later" for a podcast's card, and whether that happens by itself; only a card of whole episodes can be. */
export function RefreshSwitch({ checked, auto, splitting, onChange, onAuto }: Props) {
  return (
    <>
      <Switch
        checked={checked && !splitting}
        disabled={splitting}
        onChange={onChange}
        label="Refresh this card later"
        hint={splitting ? "Only whole episodes can be refreshed." : "Lets you swap in the newest episodes. Same card, same tag."}
      />
      {checked && !splitting && <Switch checked={auto} onChange={onAuto} label={AUTO_LABEL} hint={AUTO_HINT} />}
    </>
  );
}
