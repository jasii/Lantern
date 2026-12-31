import { getJson } from "./api";

export interface LibraryIcon {
  id: string;
  url: string;
  titles: string[];
  count: number;
}

export interface IconPage {
  items: LibraryIcon[];
  total: number;
}

export const ICON_PAGE_SIZE = 60;
export const SEARCH_DELAY_MS = 300;

export const iconsUrl = (query: string, page: number) =>
  `/api/admin/icons?q=${encodeURIComponent(query.trim())}&page=${page}&page_size=${ICON_PAGE_SIZE}`;

export const fetchIcons = (query: string, page: number) => getJson<IconPage>(iconsUrl(query, page));

/** What the picker shows: the icons loaded so far, and which page comes next. */
export interface IconResults {
  items: LibraryIcon[];
  total: number;
  page: number;
}

export const emptyResults: IconResults = { items: [], total: 0, page: 0 };

/** Adds a page to the results; an icon already shown is not listed twice. */
export function addPage(results: IconResults, page: number, data: IconPage): IconResults {
  if (page <= 1) return { items: data.items, total: data.total, page };
  const have = new Set(results.items.map((i) => i.id));
  return { items: [...results.items, ...data.items.filter((i) => !have.has(i.id))], total: data.total, page };
}

export const hasMore = (results: IconResults): boolean => results.items.length < results.total && results.page > 0;

/** The tooltip and accessible name of an icon. */
export const iconLabel = (icon: LibraryIcon): string => icon.titles.find((t) => t.trim()) ?? "Icon";

/** Runs `fn` once `ms` after the last call; `cancel` drops a pending call. */
export function debounce<A extends unknown[]>(fn: (...args: A) => void, ms: number) {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const run = (...args: A) => {
    clearTimeout(timer);
    timer = setTimeout(() => fn(...args), ms);
  };
  run.cancel = () => clearTimeout(timer);
  return run;
}
