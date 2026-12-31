/** Geometry for the profile photo crop: a square window over a picture that must always cover it. */

export const MAX_ZOOM = 5;
export const MAX_OUTPUT = 1024;
export const JPEG_QUALITY = 0.9;

export interface Size {
  w: number;
  h: number;
}

/** Zoom is a multiple of the cover scale (1 = shorter side fills the window). x and y shift the picture's centre from the window's centre, in window pixels. */
export interface CropState {
  zoom: number;
  x: number;
  y: number;
}

export interface SourceRect {
  sx: number;
  sy: number;
  side: number;
}

/** Pixels on screen per picture pixel. */
export function scaleFor(img: Size, view: number, zoom: number): number {
  return (view / Math.min(img.w, img.h)) * zoom;
}

export const clampZoom = (zoom: number) => Math.min(MAX_ZOOM, Math.max(1, zoom));

/** Keeps the picture covering the window: it can't be dragged past an edge. */
export function clampState(state: CropState, img: Size, view: number): CropState {
  const zoom = clampZoom(state.zoom);
  const scale = scaleFor(img, view, zoom);
  const maxX = Math.max(0, (img.w * scale - view) / 2);
  const maxY = Math.max(0, (img.h * scale - view) / 2);
  return { zoom, x: Math.min(maxX, Math.max(-maxX, state.x)), y: Math.min(maxY, Math.max(-maxY, state.y)) };
}

export function initialState(): CropState {
  return { zoom: 1, x: 0, y: 0 };
}

/** Moves the picture by a pixel amount. */
export function panBy(state: CropState, dx: number, dy: number, img: Size, view: number): CropState {
  return clampState({ ...state, x: state.x + dx, y: state.y + dy }, img, view);
}

/** Changes zoom so the picture point under (fx, fy), measured from the window's centre, stays put. */
export function zoomAround(state: CropState, nextZoom: number, fx: number, fy: number, img: Size, view: number): CropState {
  const zoom = clampZoom(nextZoom);
  const ratio = zoom / state.zoom;
  return clampState({ zoom, x: fx - (fx - state.x) * ratio, y: fy - (fy - state.y) * ratio }, img, view);
}

/** The square of the original picture that is inside the window, always within the picture. */
export function sourceRect(state: CropState, img: Size, view: number): SourceRect {
  const s = clampState(state, img, view);
  const scale = scaleFor(img, view, s.zoom);
  const side = Math.min(view / scale, img.w, img.h);
  const sx = Math.min(img.w - side, Math.max(0, (img.w * scale / 2 - s.x - view / 2) / scale));
  const sy = Math.min(img.h - side, Math.max(0, (img.h * scale / 2 - s.y - view / 2) / scale));
  return { sx, sy, side };
}

/** Side of the saved square: the picture's own pixels, never upscaled, at most 1024. */
export function outputSide(side: number): number {
  return Math.max(1, Math.min(MAX_OUTPUT, Math.floor(side)));
}

/** Draws the chosen square onto white and returns it as a JPEG file. */
export async function cropToFile(image: CanvasImageSource, img: Size, state: CropState, view: number): Promise<File> {
  const { sx, sy, side } = sourceRect(state, img, view);
  const out = outputSide(side);
  const canvas = document.createElement("canvas");
  canvas.width = out;
  canvas.height = out;
  const ctx = canvas.getContext("2d");
  if (!ctx) throw new Error("This browser can't crop pictures.");
  ctx.fillStyle = "#ffffff";
  ctx.fillRect(0, 0, out, out);
  ctx.drawImage(image, sx, sy, side, side, 0, 0, out, out);
  const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, "image/jpeg", JPEG_QUALITY));
  if (!blob) throw new Error("Couldn't prepare the photo. Try again.");
  return new File([blob], "photo.jpg", { type: "image/jpeg" });
}
