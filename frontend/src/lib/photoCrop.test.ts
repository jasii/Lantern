import { afterEach, describe, expect, it, vi } from "vitest";
import { clampState, cropToFile, initialState, MAX_ZOOM, outputSide, panBy, scaleFor, sourceRect, zoomAround } from "./photoCrop";

const VIEW = 300;
const shapes = { landscape: { w: 2000, h: 1000 }, portrait: { w: 1000, h: 3000 }, square: { w: 800, h: 800 } };

function insidePicture(r: { sx: number; sy: number; side: number }, img: { w: number; h: number }) {
  expect(r.sx).toBeGreaterThanOrEqual(0);
  expect(r.sy).toBeGreaterThanOrEqual(0);
  expect(r.sx + r.side).toBeLessThanOrEqual(img.w + 1e-9);
  expect(r.sy + r.side).toBeLessThanOrEqual(img.h + 1e-9);
}

describe("sourceRect", () => {
  it("centres the shorter side of a landscape picture", () => {
    expect(sourceRect(initialState(), shapes.landscape, VIEW)).toEqual({ sx: 500, sy: 0, side: 1000 });
  });

  it("centres the shorter side of a portrait picture", () => {
    expect(sourceRect(initialState(), shapes.portrait, VIEW)).toEqual({ sx: 0, sy: 1000, side: 1000 });
  });

  it("takes the whole of a square picture at zoom 1", () => {
    expect(sourceRect(initialState(), shapes.square, VIEW)).toEqual({ sx: 0, sy: 0, side: 800 });
  });

  it("halves the square at zoom 2", () => {
    const r = sourceRect({ zoom: 2, x: 0, y: 0 }, shapes.square, VIEW);
    expect(r.side).toBeCloseTo(400);
    expect(r.sx).toBeCloseTo(200);
    expect(r.sy).toBeCloseTo(200);
  });

  it("shows the left edge of a landscape picture when dragged all the way right", () => {
    const s = panBy(initialState(), 99999, 0, shapes.landscape, VIEW);
    expect(sourceRect(s, shapes.landscape, VIEW).sx).toBeCloseTo(0);
  });

  it("shows the bottom edge of a portrait picture when dragged all the way up", () => {
    const s = panBy(initialState(), 0, -99999, shapes.portrait, VIEW);
    const r = sourceRect(s, shapes.portrait, VIEW);
    expect(r.sy + r.side).toBeCloseTo(3000);
  });

  it("stays inside the picture for every shape, zoom and extreme drag", () => {
    for (const img of Object.values(shapes)) {
      for (const zoom of [1, 1.3, 2.5, MAX_ZOOM, 99]) {
        for (const [x, y] of [[0, 0], [9999, 9999], [-9999, -9999], [9999, -9999], [-37, 12]]) {
          insidePicture(sourceRect({ zoom, x, y }, img, VIEW), img);
        }
      }
    }
  });
});

describe("clampState", () => {
  it("limits zoom between 1 and 5", () => {
    expect(clampState({ zoom: 0.2, x: 0, y: 0 }, shapes.square, VIEW).zoom).toBe(1);
    expect(clampState({ zoom: 50, x: 0, y: 0 }, shapes.square, VIEW).zoom).toBe(MAX_ZOOM);
  });

  it("allows no movement along the shorter side at zoom 1", () => {
    const s = clampState({ zoom: 1, x: 500, y: 500 }, shapes.landscape, VIEW);
    expect(s.y).toBe(0);
    expect(s.x).toBe(150);
  });

  it("keeps the picture covering the window", () => {
    for (const img of Object.values(shapes)) {
      const s = clampState({ zoom: 3, x: 1e6, y: -1e6 }, img, VIEW);
      const scale = scaleFor(img, VIEW, s.zoom);
      expect(img.w * scale / 2 - Math.abs(s.x)).toBeGreaterThanOrEqual(VIEW / 2 - 1e-9);
      expect(img.h * scale / 2 - Math.abs(s.y)).toBeGreaterThanOrEqual(VIEW / 2 - 1e-9);
    }
  });
});

describe("zoomAround", () => {
  it("keeps the picture point under the pointer in place", () => {
    const img = shapes.square;
    const start = { zoom: 2, x: 40, y: -30 };
    const f = { x: 60, y: 20 };
    const point = (s: { zoom: number; x: number; y: number }) => ({ px: (f.x - s.x) / scaleFor(img, VIEW, s.zoom), py: (f.y - s.y) / scaleFor(img, VIEW, s.zoom) });
    const after = zoomAround(start, 3, f.x, f.y, img, VIEW);
    expect(after.zoom).toBe(3);
    expect(point(after).px).toBeCloseTo(point(start).px);
    expect(point(after).py).toBeCloseTo(point(start).py);
  });

  it("returns to the centre when zooming out to 1", () => {
    expect(zoomAround({ zoom: 3, x: 200, y: -200 }, 1, 100, 100, shapes.square, VIEW)).toEqual({ zoom: 1, x: 0, y: 0 });
  });
});

describe("outputSide", () => {
  it("caps at 1024 and never upscales", () => {
    expect(outputSide(3000)).toBe(1024);
    expect(outputSide(500.7)).toBe(500);
    expect(outputSide(0.2)).toBe(1);
  });
});

describe("cropToFile", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("draws the chosen square on white and returns a jpeg file", async () => {
    const ctx = { fillStyle: "", fillRect: vi.fn(), drawImage: vi.fn() };
    const canvas = {
      width: 0,
      height: 0,
      getContext: () => ctx,
      toBlob: (cb: (b: Blob | null) => void, type: string, quality: number) => {
        expect(type).toBe("image/jpeg");
        expect(quality).toBe(0.9);
        cb(new Blob(["x"], { type }));
      },
    };
    vi.stubGlobal("document", { createElement: () => canvas });
    const image = {} as CanvasImageSource;
    const file = await cropToFile(image, shapes.landscape, initialState(), VIEW);
    expect(file.type).toBe("image/jpeg");
    expect(canvas.width).toBe(1000);
    expect(canvas.height).toBe(1000);
    expect(ctx.fillStyle).toBe("#ffffff");
    expect(ctx.fillRect).toHaveBeenCalledWith(0, 0, 1000, 1000);
    expect(ctx.drawImage).toHaveBeenCalledWith(image, 500, 0, 1000, 1000, 0, 0, 1000, 1000);
  });

  it("caps the output at 1024 pixels", async () => {
    const canvas = { width: 0, height: 0, getContext: () => ({ fillRect() {}, drawImage() {} }), toBlob: (cb: (b: Blob) => void) => cb(new Blob(["x"])) };
    vi.stubGlobal("document", { createElement: () => canvas });
    await cropToFile({} as CanvasImageSource, { w: 4000, h: 4000 }, initialState(), VIEW);
    expect(canvas.width).toBe(1024);
  });

  it("fails readably when encoding gives nothing", async () => {
    const canvas = { width: 0, height: 0, getContext: () => ({ fillRect() {}, drawImage() {} }), toBlob: (cb: (b: null) => void) => cb(null) };
    vi.stubGlobal("document", { createElement: () => canvas });
    await expect(cropToFile({} as CanvasImageSource, shapes.square, initialState(), VIEW)).rejects.toThrow("Couldn't prepare the photo");
  });
});
