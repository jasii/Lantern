interface Props {
  message: string;
  /** Loads the data again. */
  onRetry: () => void;
  className?: string;
}

/** A page or list that could not load: the plain reason and a button to ask again. */
export function LoadError({ message, onRetry, className = "" }: Props) {
  return (
    <div className={`load-error ${className}`.trim()} role="alert">
      <p className="form-error">{message}</p>
      <button type="button" className="back-btn" onClick={onRetry}>Try again</button>
    </div>
  );
}
