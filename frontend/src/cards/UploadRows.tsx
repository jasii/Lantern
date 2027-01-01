import { sizeText } from "../lib/cardsCreate";
import { ProgressBar } from "./bits";
import type { Upload } from "./useUploads";

/** Uploads in progress or failed, above the tracks. */
export function UploadRows({ uploads, onRetry, onDismiss, onSeeUnfinished }: { uploads: Upload[]; onRetry: (item: Upload) => void; onDismiss: (key: number) => void; onSeeUnfinished: () => void }) {
  if (!uploads.length) return null;
  return (
    <ul className="cc-uploads cc-box" aria-label="Uploads" aria-live="polite">
      {uploads.map((u) => (
        <li key={u.key} className={u.state === "failed" ? "is-failed" : ""}>
          <div className="cc-upload-line">
            <span className="cc-upload-name">{u.file.name}</span>
            <span className="cc-hint">
              {u.state === "waiting" ? "Waiting" : u.state === "processing" ? "Reading the audio…" : u.state === "failed" ? "" : `${sizeText(u.sent)} of ${sizeText(u.file.size)}`}
            </span>
          </div>
          {u.state === "failed" ? (
            <div className="cc-upload-fail">
              <p className="form-error" role="alert">{u.problem}</p>
              {u.full && <button type="button" className="primary-btn" onClick={onSeeUnfinished}>See unfinished cards</button>}
              <button type="button" className="back-btn" onClick={() => onRetry(u)}>Try again</button>
              <button type="button" className="adm-link" onClick={() => onDismiss(u.key)}>Dismiss</button>
            </div>
          ) : (
            <div className="cc-upload-go">
              <ProgressBar percent={u.state === "processing" ? 100 : u.file.size ? Math.round((u.sent / u.file.size) * 100) : 0} label={`Uploading ${u.file.name}`} />
              <button type="button" className="cc-mini-btn" aria-label={`Cancel ${u.file.name}`} onClick={() => onDismiss(u.key)}>✕</button>
            </div>
          )}
        </li>
      ))}
    </ul>
  );
}
