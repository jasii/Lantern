import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createLongPress } from "./longPress";

beforeEach(() => vi.useFakeTimers());
afterEach(() => vi.useRealTimers());

describe("createLongPress", () => {
  it("fires after the hold time", () => {
    const onLong = vi.fn();
    const press = createLongPress(onLong, 1000);
    press.start();
    vi.advanceTimersByTime(999);
    expect(onLong).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(onLong).toHaveBeenCalledTimes(1);
  });

  it("does not fire when cancelled early", () => {
    const onLong = vi.fn();
    const press = createLongPress(onLong, 1000);
    press.start();
    vi.advanceTimersByTime(500);
    press.cancel();
    vi.advanceTimersByTime(1000);
    expect(onLong).not.toHaveBeenCalled();
    expect(press.consumeFired()).toBe(false);
  });

  it("reports a fired press once so the click can be ignored", () => {
    const press = createLongPress(() => {}, 1000);
    press.start();
    vi.advanceTimersByTime(1000);
    expect(press.consumeFired()).toBe(true);
    expect(press.consumeFired()).toBe(false);
  });

  it("restarting the press resets the timer", () => {
    const onLong = vi.fn();
    const press = createLongPress(onLong, 1000);
    press.start();
    vi.advanceTimersByTime(800);
    press.start();
    vi.advanceTimersByTime(800);
    expect(onLong).not.toHaveBeenCalled();
    vi.advanceTimersByTime(200);
    expect(onLong).toHaveBeenCalledTimes(1);
  });

  it("keeps timing when the callback is swapped mid-hold, and calls the latest one", () => {
    // A component keeps its press in one place and points a ref at the newest callback on each render.
    const first = vi.fn();
    const latest = vi.fn();
    const ref = { current: first };
    const press = createLongPress(() => ref.current(), 1000);
    press.start();
    vi.advanceTimersByTime(600);
    ref.current = latest; // re-render
    vi.advanceTimersByTime(400);
    expect(first).not.toHaveBeenCalled();
    expect(latest).toHaveBeenCalledTimes(1);
  });

  it("reset clears a fired press whose click never came", () => {
    const press = createLongPress(() => {}, 1000);
    press.start();
    vi.advanceTimersByTime(1000);
    press.reset();
    expect(press.consumeFired()).toBe(false);
  });
});
