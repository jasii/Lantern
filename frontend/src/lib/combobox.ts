/** Suggestion logic for the Combobox: pure, so it can be tested without a browser. */

export interface ComboItem {
  kind: "option" | "new";
  value: string;
}

/** Languages offered next to the ones the library already uses. The server keeps a copy for the AI's language
 * suggestions (COMMON_LANGUAGES in backend/abs_import.py): change both together. */
export const COMMON_LANGUAGES = ["English", "Spanish", "French", "German", "Italian", "Portuguese", "Dutch", "Chinese", "Japanese", "Korean", "Arabic", "Hindi"];

/** Joins lists of suggestions: trimmed, no blanks, case-insensitively unique (the first spelling wins). */
export function mergeOptions(...lists: (readonly string[] | undefined)[]): string[] {
  const seen = new Map<string, string>();
  for (const list of lists) {
    for (const raw of list ?? []) {
      const value = raw.trim();
      if (value && !seen.has(value.toLowerCase())) seen.set(value.toLowerCase(), value);
    }
  }
  return [...seen.values()];
}

/** Options that contain what was typed (starts-with first), then "Add" for a value that is not in the list yet. */
export function comboItems(options: readonly string[], query: string): ComboItem[] {
  const q = query.trim().toLowerCase();
  const matches = q ? options.filter((o) => o.toLowerCase().includes(q)) : [...options];
  const starts = matches.filter((o) => o.toLowerCase().startsWith(q));
  const rest = matches.filter((o) => !o.toLowerCase().startsWith(q));
  const items: ComboItem[] = [...starts, ...rest].map((value) => ({ kind: "option", value }));
  if (q && !options.some((o) => o.toLowerCase() === q)) items.push({ kind: "new", value: query.trim() });
  return items;
}

/** The label of an item in the list. */
export const comboLabel = (item: ComboItem) => (item.kind === "new" ? `Add "${item.value}"` : item.value);

/** The next highlighted row for an arrow key, wrapping at both ends. -1 means none. */
export function moveActive(active: number, step: 1 | -1, length: number): number {
  if (length === 0) return -1;
  if (active < 0) return step === 1 ? 0 : length - 1;
  return (active + step + length) % length;
}
