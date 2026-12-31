import { useEffect, useMemo, useRef, useState } from "react";
import { matchesOf, matchIcons, shownMatches, type Matches, type Wanted } from "../lib/cardIcons";

const DELAY_MS = 600;

/**
 * Asks which pictures fit the track names while the switch is on: at once when it is turned on, after a pause when
 * titles change. The latest answer wins.
 */
export function usePictures(on: boolean, wanted: readonly Wanted[]) {
  const key = on && wanted.length ? JSON.stringify(wanted) : "";
  const [answer, setAnswer] = useState<{ key: string; matches: Matches }>({ key: "", matches: new Map() });
  const [failed, setFailed] = useState("");
  const [again, setAgain] = useState(0);
  const latest = useRef(0);
  const wasOn = useRef(false);

  useEffect(() => {
    const turnedOn = on && !wasOn.current;
    wasOn.current = on;
    const ticket = ++latest.current;
    setFailed("");
    if (!key) return;
    const timer = setTimeout(
      () => {
        const asked = JSON.parse(key) as Wanted[];
        matchIcons(asked.map((w) => w.title)).then(
          (reply) => ticket === latest.current && setAnswer({ key, matches: matchesOf(asked, reply.icons) }),
          () => ticket === latest.current && setFailed(key),
        );
      },
      turnedOn ? 0 : DELAY_MS,
    );
    return () => clearTimeout(timer);
  }, [on, key, again]);

  const shown = useMemo(() => shownMatches(on ? wanted : [], answer.matches), [on, wanted, answer]);
  return { shown, ready: !!key && answer.key === key, failed: !!key && failed === key, retry: () => setAgain((n) => n + 1) };
}
