import { useEffect, useRef, type RefObject } from "react";

/** Closes a popup on an outside click or Escape. */
export function useDismiss(ref: RefObject<HTMLElement | null>, open: boolean, close: () => void) {
  const latest = useRef(close);
  latest.current = close;
  useEffect(() => {
    if (!open) return;
    const onClick = (e: MouseEvent) => {
      // The path, not the target: a button that removes itself when clicked is still an inside click.
      if (!ref.current || !e.composedPath().includes(ref.current)) latest.current();
    };
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && latest.current();
    document.addEventListener("click", onClick);
    document.addEventListener("keydown", onKey);
    return () => {
      document.removeEventListener("click", onClick);
      document.removeEventListener("keydown", onKey);
    };
  }, [ref, open]);
}
