import { useRef, useState, type ChangeEvent } from "react";
import { filesFromDrop, is7z } from "../upload/files";
import { sendArchive, type Outcome } from "../upload/upload";
import { ProgressBar } from "./bits";
import { useCards } from "./context";
import { RowBody } from "./rows";

/** Card files (.7z) made elsewhere or exported from Lantern: a row on the start page that opens in place. */
export function ArchiveUpload() {
  const { openCard, libraryChanged } = useCards();
  const fileInput = useRef<HTMLInputElement>(null);
  const [over, setOver] = useState(false);
  const [progress, setProgress] = useState<{ percent: number; text: string } | null>(null);
  const [results, setResults] = useState<Outcome[]>([]);
  const [problem, setProblem] = useState("");

  const upload = async (list: Iterable<File>) => {
    const files = [...list].filter(is7z);
    if (!files.length) return setResults([{ filename: "", status: "failed", message: "No card files found. Card files end in .7z." }]);

    setResults([]);
    setProgress({ percent: 0, text: `0 / ${files.length}` });
    const totalBytes = files.reduce((sum, f) => sum + f.size, 0) || 1;
    let doneBytes = 0;

    for (const [i, file] of files.entries()) {
      const lines = await sendArchive(file, (sent, total) => {
        const percent = Math.min(100, Math.round(((doneBytes + sent) / totalBytes) * 100));
        const text = sent >= total ? `Indexing ${i + 1} / ${files.length}...` : `${i + 1} / ${files.length} · ${percent}%`;
        setProgress({ percent, text });
      });
      doneBytes += file.size;
      setResults((old) => [...old, ...lines]);
    }
    setProgress(null);
    libraryChanged();
  };

  const picked = (e: ChangeEvent<HTMLInputElement>) => {
    void upload([...e.target.files!]);
    e.target.value = "";
  };

  return (
    <details className="cc-archive">
      <summary className="cc-row">
        <RowBody icon="archive" title="Finished card files" hint="Add .7z files made by Lantern" />
      </summary>
      <div
        className={`cc-archive-zone${over ? " is-over" : ""}`}
        onDragOver={(e) => (e.preventDefault(), setOver(true))}
        onDragLeave={() => setOver(false)}
        onDrop={(e) => {
          e.preventDefault();
          setOver(false);
          void filesFromDrop(e.dataTransfer).then(upload);
        }}
      >
        <p className="cc-hint">Card files end in .7z, like the ones Lantern exports. Drop them here, or choose them.</p>
        <input ref={fileInput} type="file" accept=".7z" multiple hidden tabIndex={-1} aria-label="Choose card files" onChange={picked} />
        <button type="button" className="back-btn" onClick={() => fileInput.current?.click()}>Choose card files</button>
      </div>
      {progress && (
        <div className="cc-archive-progress">
          <ProgressBar percent={progress.percent} label="Upload progress" valueText={progress.text} />
          <span className="cc-hint">{progress.text}</span>
        </div>
      )}
      {problem && <p className="form-error" role="alert">{problem}</p>}
      <ul className="cc-archive-results" role="status" aria-live="polite">
        {results.map((r, i) => (
          <li key={i} className={`is-${r.status}`}>
            {r.filename && <strong>{r.filename}</strong>} {r.message}
            {r.slug && (
              <>
                {" "}
                <button type="button" className="adm-link" onClick={() => openCard(r.slug!).catch((err: Error) => setProblem(err.message))}>Open card</button>
              </>
            )}
          </li>
        ))}
      </ul>
    </details>
  );
}
