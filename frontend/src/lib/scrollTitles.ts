import { useSyncExternalStore } from "react";

const KEY = "lantern_scroll_titles";
const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");
const listeners = new Set<() => void>();

const saved = () => localStorage.getItem(KEY);
const enabled = () => (saved() ?? (reducedMotion.matches ? "off" : "on")) === "on";
/** Off only because the device asks for less motion, not by the user's choice. */
const offByDevice = () => saved() === null && reducedMotion.matches;

function subscribe(listener: () => void) {
  listeners.add(listener);
  reducedMotion.addEventListener("change", listener);
  return () => {
    listeners.delete(listener);
    reducedMotion.removeEventListener("change", listener);
  };
}

export function setScrollTitles(on: boolean) {
  localStorage.setItem(KEY, on ? "on" : "off");
  listeners.forEach((l) => l());
}

export const useScrollTitles = () => useSyncExternalStore(subscribe, enabled);
export const useScrollTitlesOffByDevice = () => useSyncExternalStore(subscribe, offByDevice);
