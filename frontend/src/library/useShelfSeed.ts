import { useEffect, useState } from "react";
import { shelfSeed } from "../lib/cards";

/**
 * The seed for the age shelves. It is looked at again only when the library is fetched or the tab comes back,
 * so a new day never reshuffles the books under someone who is browsing.
 */
export function useShelfSeed(fetched: unknown): string {
  const [seed, setSeed] = useState(() => shelfSeed());
  useEffect(() => {
    const look = () => {
      if (document.visibilityState !== "hidden") setSeed(shelfSeed());
    };
    look();
    document.addEventListener("visibilitychange", look);
    return () => document.removeEventListener("visibilitychange", look);
  }, [fetched]);
  return seed;
}
