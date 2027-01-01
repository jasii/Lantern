import { describe, expect, it, vi } from "vitest";
import { dragScroll, wheelScroll } from "./dragScroll";

function setup(scrollWidth = 600) {
  const el = Object.assign(new EventTarget(), { scrollLeft: 100, clientWidth: 300, scrollWidth, toggleAttribute: vi.fn() });
  const view = new EventTarget();
  const off = dragScroll(el as unknown as HTMLElement, view as unknown as Window);
  const send = (to: EventTarget, type: string, props: object = {}) => {
    const e = Object.assign(new Event(type, { cancelable: true }), { pointerType: "mouse", button: 0, buttons: 1, ...props });
    to.dispatchEvent(e);
    return e;
  };
  return { el, view, off, send };
}

describe("dragScroll", () => {
  it("scrolls with the mouse and swallows only the click that ends the drag", async () => {
    const { el, view, send } = setup();
    send(el, "pointerdown", { clientX: 200 });
    send(view, "pointermove", { clientX: 150 });
    expect(el.scrollLeft).toBe(150);
    send(view, "pointerup", { buttons: 0 });
    expect(send(view, "click").defaultPrevented).toBe(true);
    await new Promise((done) => setTimeout(done, 5));
    expect(send(view, "click").defaultPrevented).toBe(false);
    send(view, "pointermove", { clientX: 50 });
    expect(el.scrollLeft).toBe(150);
  });

  it("leaves a plain click alone", () => {
    const { el, view, send } = setup();
    send(el, "pointerdown", { clientX: 200 });
    send(view, "pointermove", { clientX: 197 });
    send(view, "pointerup", { buttons: 0 });
    expect(el.scrollLeft).toBe(100);
    expect(send(view, "click").defaultPrevented).toBe(false);
  });

  it("leaves fingers, other buttons and bars that fit alone", () => {
    for (const [width, press] of [[600, { pointerType: "touch" }], [600, { button: 2 }], [300, {}]] as const) {
      const { el, view, send } = setup(width);
      send(el, "pointerdown", { clientX: 200, ...press });
      send(view, "pointermove", { clientX: 100 });
      expect(el.scrollLeft).toBe(100);
    }
  });

  it("stops when the button was let go outside the window, and when taken off", () => {
    const { el, view, off, send } = setup();
    send(el, "pointerdown", { clientX: 200 });
    send(view, "pointermove", { clientX: 100, buttons: 0 });
    expect(el.scrollLeft).toBe(100);
    off();
    send(el, "pointerdown", { clientX: 200 });
    send(view, "pointermove", { clientX: 100 });
    expect(el.scrollLeft).toBe(100);
  });
});

describe("wheelScroll", () => {
  const roll = (scrollLeft: number, props: object) => {
    const el = Object.assign(new EventTarget(), { scrollLeft, clientWidth: 300, scrollWidth: 600 });
    wheelScroll(el as unknown as HTMLElement);
    const e = Object.assign(new Event("wheel", { cancelable: true }), { deltaX: 0, deltaY: 0, deltaMode: 0, ...props });
    el.dispatchEvent(e);
    return { left: el.scrollLeft, kept: e.defaultPrevented };
  };

  it("moves the bar with a plain wheel, in pixels or lines", () => {
    expect(roll(100, { deltaY: 50 })).toEqual({ left: 150, kept: true });
    expect(roll(100, { deltaY: -2, deltaMode: 1 })).toEqual({ left: 52, kept: true });
  });

  it("leaves the page to scroll at the ends, and sideways or zooming wheels alone", () => {
    for (const [left, props] of [[0, { deltaY: -50 }], [300, { deltaY: 50 }], [100, { deltaX: 5, deltaY: 50 }], [100, { deltaY: 50, ctrlKey: true }]] as const) {
      expect(roll(left, props)).toEqual({ left, kept: false });
    }
  });
});
