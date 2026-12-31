/** The hand-picked shelves of a family's children, shared by every book a parent sees in the library. */
import { getJson, sendJson } from "./api";
import { isNetworkError } from "../offline/reachability";

export interface CuratedChild {
  id: string;
  username: string;
  avatar?: string | null;
  color?: string | null;
  avatarUrl?: string | null;
  slugs: string[];
}

/** One curated child, as seen from one book. */
export type ShelfChild = Omit<CuratedChild, "slugs"> & { on: boolean };

export interface ShelfNotice {
  text: string;
  error: boolean;
}

export const NOTICE_MS = 4000;

const URL = "/api/household/children";

/** What the shelf button says and does for one book; null means no button. */
export function shelfAction(children: ShelfChild[]) {
  if (!children.length) return null;
  const on = children.some((c) => c.on);
  if (children.length > 1) return { on, label: "Add to a child's shelf", direct: null };
  const [child] = children;
  return { on, label: on ? `Remove from ${child.username}'s shelf` : `Add to ${child.username}'s shelf`, direct: child.id };
}

export function createShelfStore() {
  let children: CuratedChild[] = [];
  let notice: ShelfNotice | null = null;
  let timer: ReturnType<typeof setTimeout> | undefined;
  // Changes on their way to the server: "childId slug" to whether the book is meant to be on the shelf.
  const pending = new Map<string, boolean>();
  const listeners = new Set<() => void>();
  let loads = 0;
  let saved = 0;

  const emit = () => listeners.forEach((listener) => listener());

  const say = (next: ShelfNotice) => {
    clearTimeout(timer);
    notice = next;
    timer = setTimeout(() => {
      notice = null;
      emit();
    }, NOTICE_MS);
  };

  const isOn = (child: CuratedChild, slug: string) => pending.get(`${child.id} ${slug}`) ?? child.slugs.includes(slug);

  const view = (slug: string): ShelfChild[] =>
    children.map((c) => ({ id: c.id, username: c.username, avatar: c.avatar, color: c.color, avatarUrl: c.avatarUrl, on: isOn(c, slug) }));

  async function load(): Promise<void> {
    const mine = ++loads;
    const before = saved;
    let next: CuratedChild[];
    try {
      next = (await getJson<{ children?: CuratedChild[] }>(`${URL}/curated-shelves`)).children ?? [];
    } catch {
      return; // keep what was there: no button on an older server, and a short network failure doesn't take it away
    }
    if (mine !== loads) return;
    // A change saved while this was on its way may be missing from the answer: ask again.
    if (before !== saved) return load();
    children = next;
    emit();
  }

  /** Puts the book on the child's shelf, or takes it off: shown at once, taken back if the server says no. */
  async function toggle(childId: string, slug: string, title: string): Promise<void> {
    const child = children.find((c) => c.id === childId);
    const key = `${childId} ${slug}`;
    if (!child || pending.has(key)) return;
    const add = !child.slugs.includes(slug);
    pending.set(key, add);
    emit();
    try {
      const path = `${URL}/${encodeURIComponent(childId)}/shelf`;
      if (add) await sendJson(path, "POST", { slug });
      else await getJson(`${path}/${encodeURIComponent(slug)}`, { method: "DELETE" });
      children = children.map((c) =>
        c.id === childId ? { ...c, slugs: add ? [...c.slugs.filter((s) => s !== slug), slug] : c.slugs.filter((s) => s !== slug) } : c,
      );
      saved++;
      say({ text: add ? `Added ${title} to ${child.username}'s shelf.` : `Removed ${title} from ${child.username}'s shelf.`, error: false });
    } catch (err) {
      say({ text: isNetworkError(err) ? "Something went wrong. Try again." : (err as Error).message, error: true });
    } finally {
      pending.delete(key);
      emit();
    }
  }

  return {
    subscribe: (listener: () => void) => {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
    /** A string, so a book only draws again when something about it changes. */
    snapshot: (slug: string): string => JSON.stringify(view(slug)),
    notice: () => notice,
    load,
    toggle,
  };
}

export type ShelfStore = ReturnType<typeof createShelfStore>;
