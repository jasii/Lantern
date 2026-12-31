import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, httpErrorMessage, jsonBody } from "../lib/api";
import { durationText, trackCount } from "../lib/cardsCreate";
import { ADMIN_SUBMISSIONS_URL, MAX_REASON, reviewAudioUrl, senderText, submissionTitle, type WaitingCard } from "../lib/submissions";
import { usePlayer } from "../player/PlayerContext";
import type { WaitingCards } from "./useWaitingCards";

interface Playing {
  id: string;
  n: number;
  state: "loading" | "playing" | "paused" | "error";
  time: number;
  length: number;
}

/** The server admin's "Cards waiting for you": listen to any track, then approve or decline. */
export function WaitingPanel({ active, waiting, libraryChanged }: { active: boolean; waiting: WaitingCards; libraryChanged: () => void }) {
  const { list, problem, reload } = waiting;
  // A plain element of its own: nothing played here reaches history, progress or continue listening.
  const [audio] = useState(() => new Audio());
  const [playing, setPlaying] = useState<Playing | null>(null);
  const [busy, setBusy] = useState("");
  const [note, setNote] = useState("");
  const [error, setError] = useState("");
  const [declining, setDeclining] = useState<WaitingCard | null>(null);
  const title = useRef<HTMLHeadingElement>(null);
  const main = usePlayer().audio;

  const stop = () => {
    audio.pause();
    audio.removeAttribute("src");
    audio.load();
    setPlaying(null);
  };

  useEffect(() => {
    const change = (to: Partial<Playing>) => setPlaying((p) => p && { ...p, ...to });
    const times = () => change({ time: audio.currentTime || 0, length: Number.isFinite(audio.duration) ? audio.duration : 0 });
    const events: Record<string, () => void> = {
      waiting: () => change({ state: "loading" }),
      playing: () => change({ state: "playing" }),
      pause: () => setPlaying((p) => p && (p.state === "error" ? p : { ...p, state: "paused" })),
      error: () => audio.getAttribute("src") && change({ state: "error" }),
      timeupdate: times,
      durationchange: times,
    };
    for (const [name, handler] of Object.entries(events)) audio.addEventListener(name, handler);
    const yieldToMain = () => audio.pause();
    main.addEventListener("play", yieldToMain);
    return () => {
      for (const [name, handler] of Object.entries(events)) audio.removeEventListener(name, handler);
      main.removeEventListener("play", yieldToMain);
      audio.pause();
      audio.removeAttribute("src");
      audio.load();
    };
  }, [audio, main]);

  useEffect(() => {
    if (!active) audio.pause();
  }, [active, audio]);

  // Someone else decided the card that is playing: it is gone from the list.
  useEffect(() => {
    if (playing && list && !list.some((c) => c.id === playing.id)) stop();
  }, [list]);

  const start = () => {
    main.pause();
    audio.play().catch((err: Error) => {
      if (err.name !== "AbortError") setPlaying((p) => p && { ...p, state: err.name === "NotAllowedError" ? "paused" : "error" });
    });
  };

  const toggle = (id: string, n: number) => {
    const same = playing?.id === id && playing.n === n;
    if (same && playing.state !== "error") {
      if (audio.paused) start();
      else audio.pause();
      return;
    }
    setPlaying({ id, n, state: "loading", time: 0, length: 0 });
    audio.src = reviewAudioUrl(id, n);
    start();
  };

  const decide = async (card: WaitingCard, what: "approve" | "decline", reason = "") => {
    if (playing?.id === card.id) stop();
    setBusy(card.id);
    setNote("");
    setError("");
    try {
      const res = await api(`${ADMIN_SUBMISSIONS_URL}/${encodeURIComponent(card.id)}/${what}`, jsonBody("POST", reason ? { reason } : {}));
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(httpErrorMessage(res.status, data));
      setNote(what === "approve" ? `Added "${submissionTitle(card)}".` : `Declined "${submissionTitle(card)}".`);
      if (what === "approve") libraryChanged();
    } catch (err) {
      setError((err as Error).message);
    }
    await reload();
    setBusy("");
    title.current?.focus({ preventScroll: true });
  };

  // Nothing at all when there is nothing to say.
  if (!list?.length && !note && !error && !(list === null && problem)) return null;

  return (
    <section className="cc-jobs" aria-labelledby="cc-waiting-title">
      <h2 id="cc-waiting-title" className="cc-jobs-title" ref={title} tabIndex={-1}>Cards waiting for you</h2>
      {list === null && problem && (
        <p className="form-error" role="alert">
          {problem} <button type="button" className="back-btn" onClick={() => void reload()}>Try again</button>
        </p>
      )}
      <p className="cc-note" role="status">{note || (list && !list.length ? "Nothing is waiting." : "")}</p>
      {error && <p className="form-error" role="alert">{error}</p>}
      <ul className="cc-job-list">
        {(list ?? []).map((card) => (
          <li key={card.id} className="cc-job cc-review">
            <div className="cc-review-head">
              <Cover url={card.coverUrl} />
              <div className="cc-review-about">
                <h3 className="cc-job-title">{submissionTitle(card)}</h3>
                {card.author && <span>{card.author}</span>}
                <span className="cc-hint">From {senderText(card)}</span>
                <span className="cc-hint">{trackCount(card.tracks)}, {durationText(card.seconds)}</span>
              </div>
            </div>
            {card.kind === "share" && <p className="cc-job-text">This book is already in the library. The family asks to have it.</p>}
            {card.trackList.length > 0 && (
              <ol className="cc-review-tracks">
                {card.trackList.map((t) => {
                  const here = playing?.id === card.id && playing.n === t.n ? playing : null;
                  const going = here?.state === "playing" || here?.state === "loading";
                  const name = t.title || `Track ${t.n}`;
                  return (
                    <li key={t.n}>
                      <div className="cc-review-track">
                        <button type="button" className="cc-play-btn" aria-label={`${going ? "Pause" : "Play"} ${name}`} disabled={!!busy} onClick={() => toggle(card.id, t.n)}>
                          <span aria-hidden="true">{going ? "❚❚" : "▶"}</span>
                        </button>
                        <span className="cc-review-name">{name}</span>
                        <span className="cc-hint">{durationText(t.seconds)}</span>
                      </div>
                      {here && (
                        <div className="cc-review-player">
                          <input
                            type="range"
                            min={0}
                            max={Math.floor(here.length || t.seconds || 0)}
                            value={Math.floor(here.time)}
                            aria-label={`Position in ${name}`}
                            aria-valuetext={`${durationText(here.time)} of ${durationText(here.length || t.seconds)}`}
                            disabled={!here.length}
                            onChange={(e) => {
                              audio.currentTime = Number(e.target.value);
                              setPlaying({ ...here, time: Number(e.target.value) });
                            }}
                          />
                          <span className="cc-hint">{durationText(here.time)} / {durationText(here.length || t.seconds)}</span>
                          {here.state === "loading" && <p className="cc-hint" role="status">Getting the audio ready…</p>}
                          {here.state === "error" && <p className="form-error" role="alert">Couldn't play that track. Press play to try again.</p>}
                        </div>
                      )}
                    </li>
                  );
                })}
              </ol>
            )}
            <div className="cc-job-actions">
              <button type="button" className="primary-btn" disabled={!!busy} aria-label={`Approve ${submissionTitle(card)}`} onClick={() => void decide(card, "approve")}>
                {busy === card.id ? "Working…" : "Approve"}
              </button>
              <button type="button" className="back-btn" disabled={!!busy} aria-label={`Decline ${submissionTitle(card)}`} onClick={() => setDeclining(card)}>Decline</button>
            </div>
          </li>
        ))}
      </ul>
      {declining && (
        <DeclineDialog
          title={submissionTitle(declining)}
          onClose={() => setDeclining(null)}
          onDecline={(reason) => void decide(declining, "decline", reason)}
        />
      )}
    </section>
  );
}

function Cover({ url }: { url: string }) {
  const [broken, setBroken] = useState(false);
  return broken || !url ? <span className="cc-review-cover" aria-hidden="true" /> : <img className="cc-review-cover" src={url} alt="" onError={() => setBroken(true)} />;
}

function DeclineDialog({ title, onClose, onDecline }: { title: string; onClose: () => void; onDecline: (reason: string) => void }) {
  const ref = useRef<HTMLDialogElement>(null);
  const [reason, setReason] = useState("");
  useEffect(() => ref.current?.showModal(), []);
  const submit = (e: FormEvent) => {
    e.preventDefault();
    ref.current?.close();
    onDecline(reason.trim());
  };
  return (
    <dialog ref={ref} className="panel adm-dialog" aria-labelledby="cc-decline-title" onClose={onClose}>
      <h2 id="cc-decline-title">Decline {title}?</h2>
      <form className="stack-form" onSubmit={submit}>
        <label className="cc-field">
          <span className="cc-label">Reason (optional, the family sees it)</span>
          <textarea className="adm-input abs-review-desc" rows={3} maxLength={MAX_REASON} value={reason} onChange={(e) => setReason(e.target.value)} />
        </label>
        <div className="modal-actions">
          <button type="button" className="back-btn" autoFocus onClick={() => ref.current?.close()}>Cancel</button>
          <button type="submit" className="danger-btn">Decline</button>
        </div>
      </form>
    </dialog>
  );
}
