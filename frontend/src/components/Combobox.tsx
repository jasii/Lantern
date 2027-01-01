import { useId, useState, type KeyboardEvent } from "react";
import { comboItems, comboLabel, moveActive, type ComboItem } from "../lib/combobox";

interface Props {
  label: string;
  value: string;
  onChange: (value: string) => void;
  options: readonly string[];
  maxLength?: number;
  placeholder?: string;
  className?: string;
}

/**
 * A text box with a list of suggestions (ARIA combobox with a listbox). Typing is free entry; a value that is
 * not in the list is offered as `Add "…"`. Arrow keys move, Enter picks, Escape closes.
 */
export function Combobox({ label, value, onChange, options, maxLength, placeholder, className }: Props) {
  const uid = useId();
  const listId = `${uid}-list`;
  const [open, setOpen] = useState(false);
  const [active, setActive] = useState(-1);
  const items = comboItems(options, value);
  const shown = open && items.length > 0;

  const pick = (item: ComboItem) => {
    onChange(item.value);
    setOpen(false);
    setActive(-1);
  };

  const onKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      if (!open) setOpen(true);
      setActive(moveActive(active, e.key === "ArrowDown" ? 1 : -1, items.length));
    } else if (e.key === "Enter" && shown && active >= 0 && items[active]) {
      e.preventDefault(); // pick the row; do not submit the form
      pick(items[active]);
    } else if (e.key === "Escape" && shown) {
      e.preventDefault(); // close the list, not the dialog around it
      e.stopPropagation();
      setOpen(false);
      setActive(-1);
    }
  };

  return (
    <div className={`combo${className ? ` ${className}` : ""}`}>
      <label htmlFor={`${uid}-input`}>{label}</label>
      <input
        id={`${uid}-input`}
        type="text"
        className="adm-input"
        role="combobox"
        aria-expanded={shown}
        aria-controls={listId}
        aria-autocomplete="list"
        aria-activedescendant={shown && active >= 0 ? `${uid}-opt-${active}` : undefined}
        autoComplete="off"
        autoCapitalize="sentences"
        maxLength={maxLength}
        placeholder={placeholder}
        value={value}
        onChange={(e) => {
          onChange(e.target.value);
          setOpen(true);
          setActive(-1);
        }}
        onFocus={() => setOpen(true)}
        onBlur={() => {
          setOpen(false);
          setActive(-1);
        }}
        onKeyDown={onKeyDown}
      />
      <ul id={listId} role="listbox" aria-label={`${label} suggestions`} className="combo-list" hidden={!shown}>
        {shown &&
          items.map((item, i) => (
            <li
              key={`${item.kind}-${item.value}`}
              id={`${uid}-opt-${i}`}
              role="option"
              aria-selected={i === active}
              className={`combo-option${i === active ? " active" : ""}${item.kind === "new" ? " new" : ""}`}
              // Keep focus in the input so the list stays open until the click lands.
              onMouseDown={(e) => e.preventDefault()}
              onClick={() => pick(item)}
            >
              {comboLabel(item)}
            </li>
          ))}
      </ul>
    </div>
  );
}
