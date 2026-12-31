import { useEffect, useId, useRef, type ReactNode } from "react";

interface Props {
  title: string;
  onClose: () => void;
  /** Goes back inside the sheet instead of closing it. */
  onBack?: () => void;
  /** Stays at the bottom while the rest scrolls. */
  footer?: ReactNode;
  className?: string;
  children: ReactNode;
}

/** A page over the card page: a dialog, the whole screen on a phone. */
export function Sheet({ title, onClose, onBack, footer, className = "", children }: Props) {
  const ref = useRef<HTMLDialogElement>(null);
  const id = useId();
  useEffect(() => ref.current?.showModal(), []);
  return (
    <dialog
      ref={ref}
      className={`panel adm-dialog cc-sheet ${className}`}
      aria-labelledby={id}
      // A dialog opened from this one closes by itself.
      onClose={(e) => e.target === e.currentTarget && onClose()}
      onClick={(e) => e.target === ref.current && ref.current?.close()}
    >
      <div className="cc-sheet-in">
        <header className="cc-sheet-head">
          {onBack && <button type="button" className="back-btn" onClick={onBack}>Back</button>}
          <h2 id={id}>{title}</h2>
          <button type="button" className="back-btn" onClick={() => ref.current?.close()}>Done</button>
        </header>
        <div className="cc-sheet-body">{children}</div>
        {footer && <footer className="cc-sheet-foot">{footer}</footer>}
      </div>
    </dialog>
  );
}
