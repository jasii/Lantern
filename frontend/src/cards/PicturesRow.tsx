import { picturesHint } from "../lib/cardIcons";
import { Switch } from "./bits";
import { Icon } from "./rows";

interface Props {
  on: boolean;
  onChange: (on: boolean) => void;
  /** Every wanted title has been asked about. */
  ready: boolean;
  /** Tracks showing a picture, chosen ones too, of all tracks. */
  found: number;
  of: number;
  failed: boolean;
  onRetry: () => void;
}

/** The "Pictures from track names" switch, with how many tracks got one. */
export function PicturesRow({ on, onChange, ready, found, of, failed, onRetry }: Props) {
  return (
    <div className="cc-options cc-pictures">
      <Switch icon={<Icon name="picture" className="cc-row-icon" />} checked={on} onChange={onChange} label="Pictures from track names" hint={picturesHint({ on, ready: ready && !failed, found, of })} />
      {failed && (
        <p className="form-error cc-pictures-fail" role="alert">
          Couldn't look for pictures. <button type="button" className="adm-link cc-link" onClick={onRetry}>Try again</button>
        </p>
      )}
    </div>
  );
}
