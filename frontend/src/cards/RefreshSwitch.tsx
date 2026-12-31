import { Switch } from "./bits";

/** "Refresh this card later" for a podcast's card; only a card of whole episodes can be. */
export function RefreshSwitch({ checked, splitting, onChange }: { checked: boolean; splitting: boolean; onChange: (checked: boolean) => void }) {
  return (
    <Switch
      checked={checked && !splitting}
      disabled={splitting}
      onChange={onChange}
      label="Refresh this card later"
      hint={splitting ? "Only whole episodes can be refreshed." : "Lets you swap in the newest episodes. Same card, same tag."}
    />
  );
}
