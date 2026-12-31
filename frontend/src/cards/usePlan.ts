import { useEffect, useState } from "react";
import type { Plan } from "../lib/cardSplit";
import { readPlan } from "./draftApi";

/**
 * The tracks the make job would write, asked for again (after a moment) whenever the request changes. Null while
 * `body` is null or nothing has come back yet.
 */
export function usePlan(draftId: string, body: object | null): { plan: Plan | null; problem: string } {
  const asked = body && draftId ? JSON.stringify(body) : "";
  const [answer, setAnswer] = useState<{ plan: Plan | null; problem: string }>({ plan: null, problem: "" });

  useEffect(() => {
    if (!asked) return setAnswer({ plan: null, problem: "" });
    let stale = false;
    const timer = setTimeout(() => {
      readPlan(draftId, JSON.parse(asked)).then(
        (plan) => !stale && setAnswer({ plan, problem: "" }),
        // A refusal is what making the card would say too.
        // The last list stays, so that rows being edited don't vanish.
        (err: Error) => !stale && setAnswer((before) => ({ plan: before.plan, problem: err.message })),
      );
    }, 400);
    return () => {
      stale = true;
      clearTimeout(timer);
    };
  }, [draftId, asked]);

  return asked ? answer : { plan: null, problem: "" };
}
