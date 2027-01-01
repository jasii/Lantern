import { useEffect, useRef, useState, type FormEvent, type ReactNode } from "react";
import { AiButton } from "../components/Ai";
import { ArtControls } from "../components/ArtControls";
import { sendJson } from "../lib/api";
import { applyCollectionArt, generateCollectionArt, resetCollectionArt, uploadCollectionArt } from "../lib/artApi";
import { CardLink, Cover, Empty, Table } from "./bits";
import { useAdmin } from "./context";
import { ShareWith } from "./ShareWith";
import { count } from "./format";
import type { Book, Collection, Collections, Suggestion } from "./types";

const SOURCE = { auto: "Auto", auto_override: "Edited", manual: "Custom" };
const collUrl = (key: string) => `/api/admin/collections/${encodeURIComponent(key)}`;
const Badge = ({ source }: { source: Collection["source"] }) => <span className={`adm-pill adm-pill-${source}`}>{SOURCE[source]}</span>;

const askAi = async (key?: string) => {
  const out = await sendJson<{ message?: string; added?: number }>("/api/admin/ai/suggest", "POST", key ? { collection_key: key } : {});
  return out.message || (out.added ? `${count(out.added, "new suggestion")}.` : "No new suggestions.");
};

const BookLabel = ({ book, children }: { book: Book; children: ReactNode }) => (
  <label className="adm-check">
    {children}
    <Cover url={book.thumb || book.cover} />
    <span>{book.title}<span className="adm-sub">{book.author}</span></span>
  </label>
);

interface Props {
  data?: Collections;
  suggestions?: Suggestion[];
  reload: () => void;
}

export function CollectionsTab({ data, suggestions, reload }: Props) {
  const [openKey, setOpenKey] = useState<string | null>(null);
  // Shown on the collection that was just created when sharing it failed.
  const [notice, setNotice] = useState("");
  const found = data?.collections.find((c) => c.key === openKey);
  // An edit can change the key before the reload has it; keep showing the old one until then.
  const last = useRef<Collection>(undefined);
  if (found) last.current = found;
  const open = openKey ? (found ?? last.current) : undefined;
  const openCollection = (key: string | null) => {
    if (key !== openKey) setNotice("");
    setOpenKey(key);
    scrollTo(0, 0);
  };

  if (open) {
    return <Detail key={open.key} collection={open} library={data!.library} notice={notice} onKeyChange={setOpenKey} reload={reload} />;
  }
  return (
    <>
      <Suggestions list={suggestions} reload={reload} />
      <List
        collections={data?.collections}
        onOpen={openCollection}
        onShareFailed={(key, message) => {
          openCollection(key);
          setNotice(message);
        }}
        reload={reload}
      />
    </>
  );
}

/** Runs a change, reloads, and reports failures. */
function useAction(reload: () => void, onError: (message: string) => void) {
  return async (work: () => Promise<unknown>) => {
    onError("");
    try {
      await work();
      reload();
    } catch (err) {
      onError((err as Error).message);
    }
  };
}

interface ListProps {
  collections?: Collection[];
  onOpen: (key: string) => void;
  onShareFailed: (key: string, message: string) => void;
  reload: () => void;
}

function List({ collections, onOpen, onShareFailed, reload }: ListProps) {
  const { onError } = useAdmin();
  const run = useAction(reload, onError);
  const [name, setName] = useState("");
  // New collections go to every household unless this is unticked.
  const [shareAll, setShareAll] = useState(true);

  const create = (e: FormEvent) => {
    e.preventDefault();
    run(async () => {
      const made = await sendJson<{ key: string }>("/api/admin/collections", "POST", { name, slugs: [] });
      setName("");
      if (shareAll) {
        try {
          await sendJson("/api/admin/sharing/share", "POST", { households: ["all"], collections: [made.key], cards: [] });
        } catch (err) {
          // The collection exists; open it so "Share with" can be retried.
          onShareFailed(made.key, `The collection was created but not shared: ${(err as Error).message} Use "Share with" below to try again.`);
        }
      }
    });
  };

  const table = (rows: Collection[], hidden: boolean) => (
    <Table head={<><th>Name</th><th className="adm-num">Cards</th><th>Type</th>{hidden && <th><span className="sr-only">Actions</span></th>}</>}>
      {rows.map((c) => (
        <tr key={c.key} className="adm-click" onClick={() => onOpen(c.key)}>
          <td><button type="button" className="adm-link">{c.name}</button></td>
          <td className="adm-num">{c.cards.length}</td>
          <td><Badge source={c.source} /></td>
          {hidden && (
            <td className="adm-num">
              <button
                type="button"
                className="back-btn"
                onClick={(e) => (e.stopPropagation(), run(() => sendJson(`${collUrl(c.key)}/restore`, "POST", {})))}
              >
                Restore
              </button>
            </td>
          )}
        </tr>
      ))}
    </Table>
  );

  const shown = collections?.filter((c) => !c.hidden) ?? [];
  const hidden = collections?.filter((c) => c.hidden) ?? [];

  return (
    <section className="panel adm-after-grid">
      <div className="panel-header coll-new-head">
        <h2>Collections</h2>
        <form className="inline-form coll-new" onSubmit={create}>
          <input type="text" className="adm-input" maxLength={60} placeholder="New collection name" aria-label="New collection name" required value={name} onChange={(e) => setName(e.target.value)} />
          <label className="adm-check">
            <input type="checkbox" checked={shareAll} onChange={(e) => setShareAll(e.target.checked)} />
            <span>Share with all families</span>
          </label>
          <button type="submit" className="primary-btn">Create</button>
        </form>
      </div>
      {collections && (shown.length ? table(shown, false) : <Empty>No collections yet.</Empty>)}
      {hidden.length > 0 && (
        <>
          <h3 className="adm-title">Hidden</h3>
          {table(hidden, true)}
        </>
      )}
    </section>
  );
}

interface DetailProps {
  collection: Collection;
  library: Book[];
  notice?: string;
  onKeyChange: (key: string | null) => void;
  reload: () => void;
}

function Detail({ collection: c, library, notice = "", onKeyChange, reload }: DetailProps) {
  const [error, setError] = useState(notice);
  const run = useAction(reload, setError);
  const [name, setName] = useState(c.name);
  const [query, setQuery] = useState("");
  const [picked, setPicked] = useState<Set<string>>(new Set());
  const [asking, setAsking] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const [info, setInfo] = useState("");

  // Stored edits get a new key when an automatic collection is first changed.
  const patch = (body: object) =>
    run(async () => {
      const out = await sendJson<{ key: string }>(collUrl(c.key), "PATCH", body);
      onKeyChange(out.key);
      setPicked(new Set());
    });

  const askForBooks = async () => {
    setAsking(true);
    setError("");
    setInfo("");
    try {
      setInfo(await askAi(c.key));
      reload();
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setAsking(false);
    }
  };

  const remove = () => {
    setConfirming(false);
    run(async () => {
      await sendJson(collUrl(c.key), "DELETE", {});
      onKeyChange(null);
    });
  };

  const restore = () =>
    run(async () => {
      await sendJson(`${collUrl(c.key)}/restore`, "POST", {});
      onKeyChange(null);
    });

  const inIt = new Set(c.slugs);
  const q = query.trim().toLowerCase();

  return (
    <section id="coll-detail" className="panel">
      <div className="panel-header">
        <button type="button" className="back-btn" onClick={() => onKeyChange(null)}>Collections</button>
        <h2>{c.name} <Badge source={c.source} /></h2>
      </div>
      {error && <p className="form-error" role="alert">{error}</p>}
      {info && <p className="summary-hint" role="status">{info}</p>}
      <form className="inline-form" onSubmit={(e) => (e.preventDefault(), patch({ name }))}>
        <input type="text" className="adm-input" maxLength={60} aria-label="Collection name" required value={name} onChange={(e) => setName(e.target.value)} />
        <button type="submit" className="primary-btn">Rename</button>
      </form>
      {confirming ? (
        <div className="adm-confirm" role="alertdialog" aria-label="Confirm">
          <p>Delete this collection? Cards stay in the library.</p>
          <div className="modal-actions">
            <button type="button" className="back-btn" autoFocus onClick={() => setConfirming(false)}>Keep collection</button>
            <button type="button" className="danger-btn" onClick={remove}>Delete</button>
          </div>
        </div>
      ) : (
        <div className="adm-actions">
          <AiButton feature="text" disabled={asking} onClick={askForBooks}>Ask AI for Cards</AiButton>
          {c.source === "auto_override" && <button type="button" className="back-btn" onClick={restore}>Reset to automatic</button>}
          <button type="button" className="danger-btn" onClick={() => setConfirming(true)}>Delete collection</button>
        </div>
      )}
      <h3 className="adm-title">Art</h3>
      <ArtControls
        what="collection"
        coverUrl={c.coverUrl}
        canReset={!!c.customArt}
        upload={async (file) => {
          // An automatic collection gets a new key when it first has its own art.
          const out = await uploadCollectionArt(c.key, file);
          onKeyChange(out.key);
          reload();
        }}
        reset={async () => {
          const out = await resetCollectionArt(c.key);
          onKeyChange(out.key);
          reload();
        }}
        ai={{
          generate: (extra) => generateCollectionArt(c.key, extra),
          apply: async (previewId) => {
            const out = await applyCollectionArt(c.key, previewId);
            onKeyChange(out.key);
            reload();
          },
        }}
      />
      <ShareWith target={{ kind: "collection", id: c.key }} onError={setError} />
      <h3 className="adm-title">Cards ({c.cards.length})</h3>
      {c.cards.length ? (
        <ul className="adm-books">
          {c.cards.map((b) => (
            <li key={b.slug}>
              <Cover url={b.cover} />
              <span><CardLink slug={b.slug} title={b.title} /><span className="adm-sub">{b.author}</span></span>
              <button type="button" className="adm-x" aria-label={`Remove ${b.title}`} onClick={() => patch({ slugs: c.slugs.filter((s) => s !== b.slug) })}>×</button>
            </li>
          ))}
        </ul>
      ) : (
        <Empty>No cards in this collection.</Empty>
      )}
      <h3 className="adm-title">Add Cards</h3>
      <form
        onSubmit={(e) => {
          e.preventDefault();
          if (picked.size) patch({ slugs: [...c.slugs, ...picked] });
        }}
      >
        <input type="search" className="adm-input" placeholder="Search titles" aria-label="Search titles" value={query} onChange={(e) => setQuery(e.target.value)} />
        <ul className="adm-books adm-pick">
          {library
            .filter((b) => !inIt.has(b.slug) && (!q || `${b.title} ${b.author}`.toLowerCase().includes(q)))
            .map((b) => (
              <li key={b.slug}>
                <BookLabel book={b}>
                  <input
                    type="checkbox"
                    checked={picked.has(b.slug)}
                    onChange={(e) => {
                      const next = new Set(picked);
                      if (e.target.checked) next.add(b.slug);
                      else next.delete(b.slug);
                      setPicked(next);
                    }}
                  />
                </BookLabel>
              </li>
            ))}
        </ul>
        <button type="submit" className="primary-btn">Add selected</button>
      </form>
    </section>
  );
}

function Suggestions({ list, reload }: { list?: Suggestion[]; reload: () => void }) {
  const [status, setStatus] = useState("");
  const [asking, setAsking] = useState(false);

  // The "2 new suggestions" note is stale once any is accepted or rejected.
  const waiting = list?.length;
  const seen = useRef(waiting);
  useEffect(() => {
    if (seen.current !== undefined && waiting !== undefined && waiting < seen.current) setStatus("");
    if (waiting !== undefined) seen.current = waiting;
  }, [waiting]);

  const suggest = async () => {
    setAsking(true);
    setStatus("Asking the AI. This can take a minute.");
    try {
      setStatus(await askAi());
      reload();
    } catch (err) {
      setStatus((err as Error).message);
    } finally {
      setAsking(false);
    }
  };

  return (
    <section className="panel">
      <div className="panel-header">
        <h2>Suggestions</h2>
        <AiButton feature="text" disabled={asking} onClick={suggest}>Suggest more</AiButton>
      </div>
      <p className="summary-hint" role="status">{status}</p>
      {list && (list.length ? list.map((s) => <SuggestionCard key={s.id} suggestion={s} reload={reload} />) : <Empty>No suggestions right now.</Empty>)}
    </section>
  );
}

function SuggestionCard({ suggestion: s, reload }: { suggestion: Suggestion; reload: () => void }) {
  const { onError } = useAdmin();
  const run = useAction(reload, onError);
  const [name, setName] = useState(s.collection_name);
  const [skipped, setSkipped] = useState<Set<string>>(new Set());
  const isNew = s.kind === "new_collection";

  const accept = () =>
    run(() =>
      sendJson(`/api/admin/ai/suggestions/${s.id}/accept`, "POST", {
        slugs: s.cards.map((b) => b.slug).filter((slug) => !skipped.has(slug)),
        name: isNew ? name : undefined,
      }),
    );

  return (
    <article className="adm-sug">
      <div className="adm-sug-head">
        {isNew ? (
          <>
            <span className="adm-pill">New collection</span>
            <input type="text" className="adm-input" maxLength={60} aria-label="Collection name" value={name} onChange={(e) => setName(e.target.value)} />
          </>
        ) : (
          <>
            <span className="adm-pill">Add to</span>
            <strong>{s.collection_name}</strong>
          </>
        )}
      </div>
      {s.reason && <p className="adm-sub">{s.reason}</p>}
      <ul className="adm-books adm-pick">
        {s.cards.map((b) => (
          <li key={b.slug}>
            <BookLabel book={b}>
              <input
                type="checkbox"
                checked={!skipped.has(b.slug)}
                onChange={() => {
                  const next = new Set(skipped);
                  if (!next.delete(b.slug)) next.add(b.slug);
                  setSkipped(next);
                }}
              />
            </BookLabel>
          </li>
        ))}
      </ul>
      <div className="adm-actions">
        <button type="button" className="primary-btn" onClick={accept}>Accept</button>
        <button type="button" className="back-btn" onClick={() => run(() => sendJson(`/api/admin/ai/suggestions/${s.id}/reject`, "POST", {}))}>Reject</button>
      </div>
    </article>
  );
}
