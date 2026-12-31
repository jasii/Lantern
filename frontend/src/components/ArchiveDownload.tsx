import { useEffect, useId, useRef, useState, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { ARCHIVE_CHOICES, copyMessage, copyRun, editedDownloadUrl, type ArchiveChoice } from "../lib/editedArchive";
import { fileLabel, isFinished, type ExportJob } from "../lib/exportJob";
import type { Card } from "../lib/types";
import { JobProgress } from "./JobProgress";

/** Starts the browser downloading a file. */
function saveFile(url: string, name = "") {
  const link = document.createElement("a");
  link.href = url;
  link.download = name;
  link.click();
}

/**
 * "Download .7z" for a card's own file, parents only. A card with no edits downloads at once;
 * an edited one asks which version first.
 */
export function ArchiveDownload({ card, className, children }: { card: Card; className: string; children: ReactNode }) {
  const [asking, setAsking] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);

  return (
    <>
      {card.hasEdits ? (
        <button ref={trigger} type="button" className={`${className} parent-only`} aria-haspopup="dialog" onClick={() => setAsking(true)}>
          {children}
        </button>
      ) : (
        <a className={`${className} parent-only`} href={card.downloadUrl} download={card.archiveName}>{children}</a>
      )}
      {asking &&
        createPortal(
          <ArchiveDialog
            card={card}
            onClose={() => {
              setAsking(false);
              trigger.current?.focus();
            }}
          />,
          document.body,
        )}
    </>
  );
}

function ArchiveDialog({ card, onClose }: { card: Card; onClose: () => void }) {
  const id = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const [choice, setChoice] = useState<ArchiveChoice>("edited");
  const [working, setWorking] = useState(false);
  const [job, setJob] = useState<ExportJob | null>(null);
  const [error, setError] = useState("");
  const run = useRef<ReturnType<typeof copyRun> | null>(null);
  const dismiss = useRef<HTMLButtonElement>(null);
  const downloadLink = useRef<HTMLAnchorElement>(null);
  const checked = useRef<HTMLInputElement>(null);
  const ready = job?.status === "done";
  const failed = !!error || (!!job && isFinished(job.status) && !ready);

  useEffect(() => {
    dialog.current?.showModal();
    return () => run.current?.stop();
  }, []);

  // The focused control goes away as the dialog moves on: keep the keyboard on the next one.
  useEffect(() => {
    if (ready) downloadLink.current?.focus();
    else if (working) dismiss.current?.focus();
    else checked.current?.focus();
  }, [working, ready]);

  const close = () => dialog.current?.close();

  const makeCopy = () => {
    setWorking(true);
    const next = copyRun(card.slug, {
      job: (now) => {
        setJob(now);
        if (now.status !== "done") return;
        next.keep();
        saveFile(editedDownloadUrl(now.jobId), now.fileName);
      },
      error: setError,
    });
    run.current = next;
  };

  const download = () => {
    if (choice === "edited") return makeCopy();
    saveFile(card.downloadUrl, card.archiveName);
    close();
  };

  const again = () => {
    run.current?.stop();
    run.current = null;
    setJob(null);
    setError("");
    setWorking(false);
  };

  return (
    <dialog
      ref={dialog}
      className="panel adm-dialog export-dialog"
      aria-labelledby={`${id}-title`}
      // React passes these up to a dialog this one was opened from, which must stay open.
      onCancel={(e) => e.stopPropagation()}
      onClose={(e) => {
        e.stopPropagation();
        run.current?.stop();
        onClose();
      }}
      onClick={(e) => {
        e.stopPropagation();
        if (e.target === dialog.current) close();
      }}
    >
      <h2 id={`${id}-title`}>Download .7z</h2>
      {!working && (
        <fieldset className="export-modes">
          <legend className="sr-only">Which version</legend>
          {ARCHIVE_CHOICES.map((c) => (
            <label key={c.choice} className="export-mode">
              <input ref={choice === c.choice ? checked : undefined} type="radio" name={`${id}-choice`} value={c.choice} checked={choice === c.choice} onChange={() => setChoice(c.choice)} />
              <span>
                <strong>{c.label}</strong>
                <span className="adm-sub">{c.hint}</span>
              </span>
            </label>
          ))}
        </fieldset>
      )}
      {job && !error && <JobProgress job={job} label="Copy progress" message={copyMessage(job)} />}
      {working && !job && !error && <p className="summary-hint" role="status">Making your copy…</p>}
      {error && <p className="form-error" role="alert">{error}</p>}
      <div className="info-actions">
        {!working && <button type="button" className="card-open-btn" onClick={download}>Download</button>}
        {ready && (
          <a ref={downloadLink} className="card-open-btn export-download" href={editedDownloadUrl(job.jobId)} download={job.fileName}>
            Download <span>{fileLabel(job)}</span>
          </a>
        )}
        {failed && <button type="button" className="back-btn" onClick={again}>Try again</button>}
        <button ref={dismiss} type="button" className="back-btn" onClick={close}>{working && !ready && !failed ? "Cancel" : "Close"}</button>
      </div>
    </dialog>
  );
}
