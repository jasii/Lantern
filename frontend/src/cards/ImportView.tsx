import { useCallback, useEffect, useState } from "react";
import { getJson } from "../lib/api";
import type { AbsSource } from "../lib/absSources";
import { AbsBrowser } from "./AbsBrowser";
import { AbsImport, type ImportStart } from "./AbsImport";
import { AbsServers } from "./AbsServers";
import { PageHead } from "./bits";
import { useCards } from "./context";

const SOURCES = "/api/admin/abs-sources";

/** Import from Audiobookshelf: servers on top, then the book browser; review and the running job take its place. */
export function ImportView({ active }: { active: boolean }) {
  const { libraryChanged } = useCards();
  const [sources, setSources] = useState<AbsSource[] | null>(null);
  const [problem, setProblem] = useState("");
  const [importing, setImporting] = useState<ImportStart | null>(null);
  // A new browser (and so a fresh book list) after cards were made.
  const [revision, setRevision] = useState(0);

  const load = useCallback(async () => {
    try {
      setSources((await getJson<{ sources: AbsSource[] }>(SOURCES)).sources);
      setProblem("");
    } catch (err) {
      setProblem((err as Error).message);
      setSources((now) => now ?? []);
    }
  }, []);

  useEffect(() => {
    if (active) void load();
  }, [active, load]);

  // After a reload, or coming back from the start screen, pick up an import that is still running.
  const watching = active && !importing;
  useEffect(() => {
    if (!watching) return;
    let stale = false;
    getJson<{ jobs: { id: string; kind: string; status: string }[] }>("/api/admin/abs-import/jobs").then(
      ({ jobs }) => {
        const running = jobs.find((j) => j.kind === "import" && j.status === "running");
        if (!stale && running) setImporting({ kind: "job", jobId: running.id });
      },
      () => undefined, // not needed to browse; real problems show when an import is started
    );
    return () => {
      stale = true;
    };
  }, [watching]);

  return (
    <div className="cc-import">
      <PageHead title="Audiobookshelf">
        Pick books from your Audiobookshelf server and make them into cards.
      </PageHead>
      {problem && <p className="form-error" role="alert">{problem}</p>}
      {importing ? (
        <AbsImport
          start={importing}
          onClose={(changed) => {
            setImporting(null);
            if (changed) {
              setRevision((n) => n + 1);
              libraryChanged();
            }
          }}
        />
      ) : sources === null ? (
        <p className="cc-loading" role="status">Loading…</p>
      ) : (
        <div className="panel cc-work-panel">
          <AbsServers sources={sources} reload={load} onError={setProblem} />
          {sources.length > 0 && <AbsBrowser key={revision} sources={sources} onReview={(source, items) => setImporting({ kind: "review", source, items })} />}
        </div>
      )}
    </div>
  );
}
