import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { fadedVolume, fadeFactor, formatLeft, minutesRemaining, startSleepTimer, storyRemainingMs } from "./sleepTimer";

describe("fadeFactor", () => {
  it("stays at full volume before the last minute", () => {
    expect(fadeFactor(120_000)).toBe(1);
    expect(fadeFactor(60_000)).toBe(1);
  });
  it("falls in a straight line over the last minute", () => {
    expect(fadeFactor(30_000)).toBe(0.5);
    expect(fadeFactor(15_000)).toBe(0.25);
  });
  it("is silent at the end", () => {
    expect(fadeFactor(0)).toBe(0);
    expect(fadeFactor(-5)).toBe(0);
  });
});

describe("fadedVolume", () => {
  it("scales the chosen volume, which the account max already caps", () => {
    expect(fadedVolume(80, 0.5)).toBeCloseTo(0.4);
    expect(fadedVolume(80, 1)).toBeCloseTo(0.8);
    expect(fadedVolume(150, 1)).toBe(1);
  });
});

describe("storyRemainingMs", () => {
  it("adds the rest of this track and later tracks", () => {
    expect(storyRemainingMs([100, 200, 300], 1, 50)).toBe(450_000);
  });
  it("shortens with a faster speed", () => {
    expect(storyRemainingMs([100, 100], 0, 0, 2)).toBe(100_000);
  });
  it("never goes negative", () => {
    expect(storyRemainingMs([10], 0, 99)).toBe(0);
  });
});

describe("formatLeft", () => {
  it("formats minutes and seconds, rounding up", () => {
    expect(formatLeft(125_000)).toBe("2:05");
    expect(formatLeft(59_001)).toBe("1:00");
    expect(formatLeft(0)).toBe("0:00");
  });
});

describe("startSleepTimer", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(0);
  });
  afterEach(() => vi.useRealTimers());

  const run = (minutes: number) => {
    const started = Date.now();
    const onTick = vi.fn();
    const onEnd = vi.fn();
    const cancel = startSleepTimer({ remaining: () => minutesRemaining(started, minutes, Date.now()), onTick, onEnd });
    return { onTick, onEnd, cancel };
  };

  it("reports full volume, then fades in the last minute", () => {
    const { onTick } = run(2);
    expect(onTick).toHaveBeenLastCalledWith({ remainingMs: 120_000, factor: 1 });
    vi.advanceTimersByTime(90_000);
    expect(onTick).toHaveBeenLastCalledWith({ remainingMs: 30_000, factor: 0.5 });
  });

  it("ends once, at the deadline", () => {
    const { onEnd, onTick } = run(1);
    vi.advanceTimersByTime(59_000);
    expect(onEnd).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1_000);
    expect(onEnd).toHaveBeenCalledTimes(1);
    expect(onTick).toHaveBeenLastCalledWith({ remainingMs: 0, factor: 0 });
    vi.advanceTimersByTime(10_000);
    expect(onEnd).toHaveBeenCalledTimes(1);
  });

  it("cancel stops ticks and never calls onEnd", () => {
    const { onEnd, onTick, cancel } = run(1);
    cancel();
    const calls = onTick.mock.calls.length;
    vi.advanceTimersByTime(120_000);
    expect(onTick.mock.calls.length).toBe(calls);
    expect(onEnd).not.toHaveBeenCalled();
  });
});
