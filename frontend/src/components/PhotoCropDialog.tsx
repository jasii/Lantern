import { useCallback, useEffect, useRef, useState, type KeyboardEvent, type PointerEvent } from "react";
import { createPortal } from "react-dom";
import { clampState, cropToFile, initialState, MAX_ZOOM, panBy, scaleFor, zoomAround, type CropState, type Size } from "../lib/photoCrop";

interface Props {
  file: File;
  onCancel: () => void;
  onConfirm: (cropped: File) => void;
}

const KEY_STEP = 16;
const BAD_PICTURE = "Couldn't open that picture. Pick another one.";

interface ViewProps {
  src: string | null;
  size: number;
  state: CropState;
  natural: Size | null;
  error: string;
  working: boolean;
  area?: React.Ref<HTMLDivElement>;
  image?: React.Ref<HTMLImageElement>;
  onLoad?: () => void;
  onError?: () => void;
  onZoom?: (zoom: number) => void;
  onKeyDown?: (e: KeyboardEvent<HTMLDivElement>) => void;
  onPointerDown?: (e: PointerEvent<HTMLDivElement>) => void;
  onPointerMove?: (e: PointerEvent<HTMLDivElement>) => void;
  onPointerUp?: (e: PointerEvent<HTMLDivElement>) => void;
  onCancel?: () => void;
  onUse?: () => void;
}

/** What the crop dialog shows; the behaviour lives in PhotoCropDialog. */
export function PhotoCropView(p: ViewProps) {
  const scale = p.natural && p.size ? scaleFor(p.natural, p.size, p.state.zoom) : 1;
  return (
    <>
      <h2 id="crop-title">Position the photo</h2>
      <p className="summary-hint" id="crop-hint">Drag to move, scroll or pinch to zoom</p>
      <div
        ref={p.area}
        className="crop-area"
        tabIndex={0}
        role="group"
        aria-label="Photo position. Use the arrow keys to move the picture."
        aria-describedby="crop-hint"
        onKeyDown={p.onKeyDown}
        onPointerDown={p.onPointerDown}
        onPointerMove={p.onPointerMove}
        onPointerUp={p.onPointerUp}
        onPointerCancel={p.onPointerUp}
      >
        {p.src && !p.error && (
          <img
            ref={p.image}
            className="crop-img"
            src={p.src}
            alt=""
            draggable={false}
            onLoad={p.onLoad}
            onError={p.onError}
            style={
              p.natural
                ? { width: p.natural.w * scale, height: p.natural.h * scale, transform: `translate(calc(-50% + ${p.state.x}px), calc(-50% + ${p.state.y}px))` }
                : { visibility: "hidden" }
            }
          />
        )}
        <div className="crop-ring" style={p.size ? { width: p.size, height: p.size } : undefined} aria-hidden="true" />
      </div>
      <label className="crop-zoom">
        <span>Zoom</span>
        <input type="range" min={1} max={MAX_ZOOM} step={0.01} value={p.state.zoom} disabled={!p.natural || !!p.error} onChange={(e) => p.onZoom?.(Number(e.target.value))} />
      </label>
      {p.error && <p className="form-error" role="alert">{p.error}</p>}
      <div className="modal-actions">
        <button type="button" className="back-btn" onClick={p.onCancel}>Cancel</button>
        <button type="button" className="primary-btn" disabled={!p.natural || !!p.error || p.working} onClick={p.onUse}>Use photo</button>
      </div>
    </>
  );
}

/** Modal crop step on top of whatever dialog is open. Escape or a backdrop click closes only this one. */
export function PhotoCropDialog({ file, onCancel, onConfirm }: Props) {
  const dialog = useRef<HTMLDialogElement>(null);
  const area = useRef<HTMLDivElement>(null);
  const image = useRef<HTMLImageElement>(null);
  const [src, setSrc] = useState<string | null>(null);
  const [natural, setNatural] = useState<Size | null>(null);
  const [size, setSize] = useState(0);
  const [state, setState] = useState<CropState>(initialState);
  const [error, setError] = useState("");
  const [working, setWorking] = useState(false);
  // Latest values for the native listeners and pointer handlers.
  const live = useRef({ natural, size, state });
  live.current = { natural, size, state };
  const pointers = useRef(new Map<number, { x: number; y: number }>());

  useEffect(() => {
    const url = URL.createObjectURL(file);
    setSrc(url);
    return () => URL.revokeObjectURL(url);
  }, [file]);

  useEffect(() => dialog.current?.showModal(), []);

  // The circle is 84% of the square area, so the dimmed picture shows around it.
  useEffect(() => {
    const el = area.current;
    if (!el) return;
    const measure = () => setSize(Math.round(el.clientWidth * 0.84));
    measure();
    if (typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  // Keep the picture covering the circle when the area resizes.
  useEffect(() => {
    if (natural && size) setState((s) => clampState(s, natural, size));
  }, [natural, size]);

  const centre = (clientX: number, clientY: number) => {
    const r = area.current!.getBoundingClientRect();
    return { x: clientX - r.left - r.width / 2, y: clientY - r.top - r.height / 2 };
  };

  const zoomTo = useCallback((next: (zoom: number) => number, fx: number, fy: number) => {
    const { natural: n, size: v } = live.current;
    if (!n || !v) return;
    setState((s) => zoomAround(s, next(s.zoom), fx, fy, n, v));
  }, []);

  // Non-passive, so the page doesn't scroll while the picture zooms.
  useEffect(() => {
    const el = area.current;
    if (!el) return;
    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      const delta = e.deltaY * (e.deltaMode === 1 ? 16 : 1);
      const r = el.getBoundingClientRect();
      zoomTo((z) => z * Math.exp(-delta * 0.0015), e.clientX - r.left - r.width / 2, e.clientY - r.top - r.height / 2);
    };
    el.addEventListener("wheel", onWheel, { passive: false });
    return () => el.removeEventListener("wheel", onWheel);
  }, [zoomTo]);

  const down = (e: PointerEvent<HTMLDivElement>) => {
    e.currentTarget.setPointerCapture?.(e.pointerId);
    pointers.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
  };

  const move = (e: PointerEvent<HTMLDivElement>) => {
    const map = pointers.current;
    const prev = map.get(e.pointerId);
    const { natural: n, size: v } = live.current;
    if (!prev || !n || !v) return;
    const others = [...map.entries()].filter(([id]) => id !== e.pointerId).map(([, p]) => p);
    const next = { x: e.clientX, y: e.clientY };
    map.set(e.pointerId, next);
    if (others.length === 0) {
      setState((s) => panBy(s, next.x - prev.x, next.y - prev.y, n, v));
      return;
    }
    // Two fingers: zoom by the change in distance, and follow the midpoint.
    const o = others[0];
    const before = { x: (prev.x + o.x) / 2, y: (prev.y + o.y) / 2, d: Math.hypot(prev.x - o.x, prev.y - o.y) };
    const after = { x: (next.x + o.x) / 2, y: (next.y + o.y) / 2, d: Math.hypot(next.x - o.x, next.y - o.y) };
    const c = centre(after.x, after.y);
    setState((s) => {
      const zoomed = before.d > 0 ? zoomAround(s, s.zoom * (after.d / before.d), c.x, c.y, n, v) : s;
      return panBy(zoomed, after.x - before.x, after.y - before.y, n, v);
    });
  };

  const up = (e: PointerEvent<HTMLDivElement>) => {
    pointers.current.delete(e.pointerId);
  };

  const key = (e: KeyboardEvent<HTMLDivElement>) => {
    const moves: Record<string, [number, number]> = { ArrowLeft: [-KEY_STEP, 0], ArrowRight: [KEY_STEP, 0], ArrowUp: [0, -KEY_STEP], ArrowDown: [0, KEY_STEP] };
    const m = moves[e.key];
    const { natural: n, size: v } = live.current;
    if (!m || !n || !v) return;
    e.preventDefault();
    setState((s) => panBy(s, m[0], m[1], n, v));
  };

  const use = async () => {
    const el = image.current;
    if (!el || !natural || !size) return;
    setWorking(true);
    try {
      onConfirm(await cropToFile(el, natural, state, size));
    } catch (err) {
      setError((err as Error).message);
      setWorking(false);
    }
  };

  // Native <dialog> closes only the top modal on Escape. The portal would still bubble React events to the dialog and form below, so stop them here.
  return createPortal(
    <dialog
      ref={dialog}
      className="panel adm-dialog crop-dialog"
      aria-labelledby="crop-title"
      onClose={(e) => {
        e.stopPropagation();
        onCancel();
      }}
      onClick={(e) => {
        e.stopPropagation();
        // A click on the backdrop lands on the dialog itself, outside its box.
        const r = e.currentTarget.getBoundingClientRect();
        if (e.target === e.currentTarget && (e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom)) onCancel();
      }}
      onKeyDown={(e) => e.stopPropagation()}
      onSubmit={(e) => e.stopPropagation()}
    >
      <PhotoCropView
        src={src}
        size={size}
        state={state}
        natural={natural}
        error={error}
        working={working}
        area={area}
        image={image}
        onLoad={() => {
          const el = image.current;
          if (el && el.naturalWidth > 0 && el.naturalHeight > 0) setNatural({ w: el.naturalWidth, h: el.naturalHeight });
          else setError(BAD_PICTURE);
        }}
        onError={() => setError(BAD_PICTURE)}
        onZoom={(z) => zoomTo(() => z, 0, 0)}
        onKeyDown={key}
        onPointerDown={down}
        onPointerMove={move}
        onPointerUp={up}
        onCancel={onCancel}
        onUse={use}
      />
    </dialog>,
    document.body,
  );
}
