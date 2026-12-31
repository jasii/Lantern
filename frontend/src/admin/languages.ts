const LANG_NAMES: Record<string, string> = { en: "English", es: "Spanish", fr: "French", de: "German", it: "Italian", pt: "Portuguese", unknown: "Unknown" };
export const langName = (code: string) => LANG_NAMES[code] || code.toUpperCase();

/** The codes a card can be given: the ones with a name, then any other the library already uses. */
export const languageChoices = (used: string[]): string[] =>
  [...new Set([...Object.keys(LANG_NAMES), ...used])].filter((code) => code !== "unknown");
