/** The print sheet page: which cards are picked, the request, and plain error text. */

export const MAX_SHEET_CARDS = 90;
export const CARDS_PER_PAGE = 9;
export const SHEET_URL = "/api/admin/print-sheet";
export const SHEET_FILE = "lantern-cards.pdf";
export const PAPERS = [
  { id: "letter", name: "Letter" },
  { id: "a4", name: "A4" },
] as const;
export type Paper = (typeof PAPERS)[number]["id"];

export const sheetFull = (slugs: readonly unknown[]) => slugs.length >= MAX_SHEET_CARDS;

/** The list with `slug` added at the end. The same list when it is already there or the sheet is full. */
export function addSlug(slugs: readonly string[], slug: string): string[] {
  if (slugs.includes(slug) || sheetFull(slugs)) return [...slugs];
  return [...slugs, slug];
}

export const removeSlug = (slugs: readonly string[], slug: string) => slugs.filter((s) => s !== slug);

export function toggleSlug(slugs: readonly string[], slug: string): string[] {
  return slugs.includes(slug) ? removeSlug(slugs, slug) : addSlug(slugs, slug);
}

/** Picked slugs that the library no longer has. */
export const dropMissing = (slugs: readonly string[], known: ReadonlySet<string>) => slugs.filter((s) => known.has(s));

export const sheetBody = (slugs: readonly string[], paper: Paper, cropMarks: boolean) => ({ slugs: [...slugs], paper, cropMarks });

export const pageCountFor = (cards: number) => Math.ceil(Math.max(0, cards) / CARDS_PER_PAGE);

/** "3 cards", "1 card". */
export const cardCount = (n: number) => `${n} ${n === 1 ? "card" : "cards"}`;

/** "12 cards, 2 pages". */
export const sheetSummary = (n: number) => (n === 0 ? "No cards picked" : `${cardCount(n)}, ${pageCountFor(n)} ${pageCountFor(n) === 1 ? "page" : "pages"}`);

/** Why Download is off, or "". */
export const sheetBlocker = (n: number) => (n === 0 ? "Pick at least one card" : "");

/** "Card not found: a, b" from the server, as a sentence naming the cards. */
export function missingSlugs(detail: string): string[] {
  const m = /^Card not found:\s*(.+)$/.exec(detail.trim());
  return m ? m[1].split(",").map((s) => s.trim()).filter(Boolean) : [];
}

export function sheetProblem(status: number, detail = ""): string {
  if (status === 404) {
    const missing = missingSlugs(detail);
    return missing.length ? `These cards are no longer in the library: ${missing.join(", ")}. Remove them and try again.` : "A picked card is no longer in the library. Remove it and try again.";
  }
  if (status === 422) return `A sheet holds ${MAX_SHEET_CARDS} cards at most. Remove some and try again.`;
  if (status === 403) return "Only the server admin can print sheets.";
  return detail || "The sheet could not be made. Try again.";
}

/** The page count the server reports, or null when the header is missing or odd. */
export function pageCountHeader(value: string | null): number | null {
  const n = Number.parseInt(value ?? "", 10);
  return Number.isFinite(n) && n > 0 ? n : null;
}
