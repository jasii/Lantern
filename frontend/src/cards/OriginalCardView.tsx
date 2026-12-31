import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, jsonBody } from "../lib/api";
import { isRunning, jobProblem, jobStatusText, JOBS_URL, openableSlug, percentDone, sentForApproval, type CardJob } from "../lib/cardJobs";
import { APPROVAL_NOTE } from "../lib/addCards";
import { cardLink, linkFromRecords, NO_LINK_ON_TAG, NOT_A_LINK, ORIGINAL_CARDS_URL, READ_PROBLEM, scanProblem, startOutcome, startProblem, type Added, type OriginalCardStart, type TagRecord } from "../lib/originalCards";
import { PageHead, ProgressBar } from "./bits";
import { useCards } from "./context";
import { useJob } from "./useJob";

/** Just the parts of Web NFC used here (Chrome on Android). */
interface NdefReader {
  onreading: ((event: { message: { records: readonly TagRecord[] } }) => void) | null;
  onreadingerror: (() => void) | null;
  scan: (options: { signal: AbortSignal }) => Promise<void>;
}
declare global {
  interface Window {
    NDEFReader?: new () => NdefReader;
  }
}

export function OriginalCardView({ active, ask = false }: { active: boolean; ask?: boolean }) {
  const [link, setLink] = useState("");
  const [starting, setStarting] = useState(false);
  const [problem, setProblem] = useState("");
  const [added, setAdded] = useState<Added | null>(null);
  const [scanning, setScanning] = useState(false);
  const scan = useRef<AbortController | null>(null);
  const input = useRef<HTMLInputElement>(null);
  const refocus = useRef(false);
  const canScan = "NDEFReader" in window && window.isSecureContext;

  const stopScan = () => {
    scan.current?.abort();
    scan.current = null;
    setScanning(false);
  };

  useEffect(() => {
    if (!active) stopScan();
  }, [active]);
  useEffect(() => () => scan.current?.abort(), []);

  useEffect(() => {
    if (added || !refocus.current) return;
    refocus.current = false;
    input.current?.focus();
  }, [added]);

  const send = async (value: string) => {
    setStarting(true);
    setProblem("");
    try {
      const res = await api(ORIGINAL_CARDS_URL, jsonBody("POST", { link: value }));
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setProblem(startProblem(res.status, data?.detail));
      } else {
        setLink("");
        setAdded(startOutcome(data as OriginalCardStart));
      }
    } catch {
      setProblem(startProblem(0));
    }
    setStarting(false);
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    const value = cardLink(link);
    if (!value) {
      setProblem(NOT_A_LINK);
      input.current?.focus();
      return;
    }
    stopScan();
    void send(value);
  };

  const startScan = async () => {
    const Reader = window.NDEFReader;
    if (!Reader) return;
    stopScan();
    const mine = new AbortController();
    scan.current = mine;
    setProblem("");
    setScanning(true);
    try {
      const reader = new Reader();
      reader.onreading = ({ message }) => {
        if (mine.signal.aborted) return;
        const found = linkFromRecords(message.records);
        if (!found) {
          setProblem(NO_LINK_ON_TAG);
          return;
        }
        stopScan();
        void send(found);
      };
      reader.onreadingerror = () => {
        if (!mine.signal.aborted) setProblem(READ_PROBLEM);
      };
      await reader.scan({ signal: mine.signal });
    } catch (err) {
      if (mine.signal.aborted) return;
      stopScan();
      setProblem(scanProblem((err as Error).name));
    }
  };

  const another = () => {
    refocus.current = true;
    setProblem("");
    setAdded(null);
  };

  return (
    <div className="cc-create">
      <PageHead title="An original card">
        Save the book on an original card you own to your library.
      </PageHead>
      {ask && !added && <p className="cc-approval-note">{APPROVAL_NOTE}</p>}
      {added && "jobId" in added && <Adding key={added.jobId} jobId={added.jobId} onAnother={another} />}
      {added && "slug" in added && (
        <Outcome heading={added.title} text="This book is already in your library." slug={added.slug} onAnother={another} />
      )}
      {added && "waiting" in added && (
        <Outcome heading="Sent for approval" text="Your family already sent this card. It is waiting for the Lantern admin." slug="" onAnother={another} />
      )}
      {!added && (
        <section className="cc-making panel">
          <form className="cc-making" noValidate onSubmit={submit}>
            <label className="cc-field">
              <span className="cc-label">Card's link</span>
              <input
                ref={input}
                type="url"
                className="adm-input cc-link-input"
                autoComplete="off"
                autoCapitalize="off"
                spellCheck={false}
                placeholder="Paste the link"
                aria-describedby="cc-original-help"
                value={link}
                disabled={starting}
                onChange={(e) => (setLink(e.target.value), setProblem(""))}
              />
            </label>
            <p className="cc-hint" id="cc-original-help">
              To find the link, hold the card to your phone with a free NFC reader app. It shows a web address: copy all of it.
            </p>
            <div className="cc-making-actions">
              <button type="submit" className="primary-btn" disabled={starting || !link.trim()}>{starting ? "Starting…" : "Add to library"}</button>
              {canScan && !scanning && <button type="button" className="back-btn" disabled={starting} onClick={() => void startScan()}>Scan card</button>}
              {scanning && <button type="button" className="back-btn" onClick={stopScan}>Stop</button>}
            </div>
          </form>
          <p className="cc-hint" role="status">{scanning ? "Hold the card to the back of your phone." : ""}</p>
          {problem && <p className="form-error" role="alert">{problem}</p>}
        </section>
      )}
    </div>
  );
}

/** A finished answer: what happened, the book when there is one, and the way to add another. */
function Outcome({ heading, text, slug, failed, onAnother }: { heading: string; text: string; slug: string; failed?: boolean; onAnother: () => void }) {
  const { openCard } = useCards();
  const [problem, setProblem] = useState("");
  const title = useRef<HTMLParagraphElement>(null);
  useEffect(() => title.current?.focus({ preventScroll: true }), []);
  return (
    <section className="cc-making panel" aria-live="polite">
      <p className="cc-making-title" ref={title} tabIndex={-1}>{heading}</p>
      <p className={failed ? "form-error" : undefined} role="status">{text}</p>
      {problem && <p className="form-error" role="alert">{problem}</p>}
      <div className="cc-making-actions">
        {slug && <button type="button" className="primary-btn" onClick={() => openCard(slug).catch((err: Error) => setProblem(err.message))}>Open the book</button>}
        <button type="button" className={slug ? "back-btn" : "primary-btn"} onClick={onAnother}>Add another card</button>
      </div>
    </section>
  );
}

/** The add job: progress and Cancel, then the book (or what went wrong). */
function Adding({ jobId, onAnother }: { jobId: string; onAnother: () => void }) {
  const { libraryChanged } = useCards();
  const { job, problem, set } = useJob(jobId);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState("");
  const cancelButton = useRef<HTMLButtonElement>(null);
  const slug = job ? openableSlug(job) : "";

  useEffect(() => cancelButton.current?.focus({ preventScroll: true }), []);

  const sent = !!job && sentForApproval(job);

  const told = useRef(false);
  useEffect(() => {
    if (!slug || told.current) return;
    told.current = true;
    libraryChanged();
  }, [slug, libraryChanged]);

  const cancel = async () => {
    setBusy(true);
    setNote("");
    try {
      const res = await api(`${JOBS_URL}/${jobId}/cancel`, jsonBody("POST", {}));
      if (!res.ok) throw new Error("Could not stop it. Try again.");
      set((await res.json()) as CardJob);
    } catch (err) {
      setNote((err as Error).message);
    }
    setBusy(false);
  };

  if (job && !isRunning(job)) {
    const title = job.results?.[0]?.title;
    if (sent) {
      return <Outcome heading={title || "Original card"} text="Sent for approval. It shows in the library once the Lantern admin approves it." slug="" onAnother={onAnother} />;
    }
    return slug ? (
      <Outcome heading={title || "Book ready"} text="The book is in your library." slug={slug} onAnother={onAnother} />
    ) : (
      <Outcome
        heading={job.status === "done" ? "The book could not be added" : "Stopped"}
        text={jobProblem(job) || jobStatusText(job)}
        slug=""
        failed={job.status !== "cancelled"}
        onAnother={onAnother}
      />
    );
  }

  const status = job ? jobStatusText(job) : "Getting ready";
  return (
    <section className="cc-making panel" aria-live="polite">
      {(problem || note) && <p className="form-error" role="alert">{problem || note}</p>}
      <p className="cc-making-title">Adding your book</p>
      <ProgressBar percent={job ? percentDone(job) : 0} label="Adding the book" valueText={status} />
      <p role="status">{status}</p>
      <p className="cc-hint">You can leave this page. The book keeps downloading and shows under Cards.</p>
      <div className="cc-making-actions">
        <button ref={cancelButton} type="button" className="back-btn" disabled={busy} onClick={() => void cancel()}>{busy ? "Stopping…" : "Cancel"}</button>
      </div>
    </section>
  );
}
