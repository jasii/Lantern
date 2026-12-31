import type { Card } from "../lib/types";

// Playback speed, only for Stories books; remembered per book.
export const MIN_SPEED = 0.5;
export const MAX_SPEED = 2;
export const SPEED_STEP = 0.05;
// Quick presets shown as chips next to the slider.
export const PRESET_SPEEDS = [0.75, 1, 1.25, 1.5, 2];

// Clamp to 0.5..2.0 and round to the nearest 0.05; anything unusable becomes 1x.
export function snapSpeed(value: number): number {
  if (!Number.isFinite(value)) return 1;
  const clamped = Math.min(MAX_SPEED, Math.max(MIN_SPEED, value));
  return Math.round(Math.round(clamped / SPEED_STEP) * SPEED_STEP * 100) / 100;
}

export const formatSpeed = (speed: number) => `${parseFloat(speed.toFixed(2))}x`;

export const hasSpeedControl = (card: Card | null | undefined) => (card?.card?.Category || "").toLowerCase() === "stories";

const key = (card: Card) => `lantern.speed.${card.slug}`;

export function speedFor(card: Card | null | undefined): number {
  if (!card || !hasSpeedControl(card)) return 1;
  const saved = parseFloat(localStorage.getItem(key(card)) ?? "");
  return Number.isFinite(saved) ? snapSpeed(saved) : 1;
}

export const saveSpeed = (card: Card, speed: number) => localStorage.setItem(key(card), String(snapSpeed(speed)));
