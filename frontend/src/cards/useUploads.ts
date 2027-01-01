import { useCallback, useRef, useState } from "react";
import { sortOutFiles, type DraftReply } from "../lib/cardsCreate";
import { sendAudio } from "./draftApi";

export interface Upload {
  key: number;
  file: File;
  state: "waiting" | "sending" | "processing" | "failed";
  sent: number;
  problem: string;
  /** The family has as many unfinished cards as it may. */
  full?: boolean;
}

/**
 * The upload queue of one page: one file at a time, all into one draft. `draft` holds that draft's id (the first upload
 * sets it); `onReply` gets the server's list after each file.
 */
export function useUploads(draft: { current: string }, onReply: (reply: DraftReply) => void) {
  const [uploads, setUploads] = useState<Upload[]>([]);
  const [notice, setNotice] = useState("");
  const seq = useRef(0);
  const queue = useRef<Promise<void>>(Promise.resolve());
  const aborts = useRef(new Map<number, () => void>());
  const cancelled = useRef(new Set<number>());
  const reply$ = useRef(onReply);
  reply$.current = onReply;

  const patch = (key: number, change: Partial<Upload>) => setUploads((all) => all.map((u) => (u.key === key ? { ...u, ...change } : u)));

  const send = useCallback(
    async (item: Upload) => {
      if (cancelled.current.has(item.key)) return;
      patch(item.key, { state: "sending", sent: 0, problem: "", full: false });
      const first = !draft.current;
      const sending = sendAudio(item.file, draft.current, (sent, total) => patch(item.key, { sent, state: sent >= total ? "processing" : "sending" }));
      aborts.current.set(item.key, sending.abort);
      try {
        const reply = await sending.done;
        draft.current = reply.draftId;
        reply$.current(reply);
        setUploads((all) => all.filter((u) => u.key !== item.key));
      } catch (err) {
        patch(item.key, { state: "failed", problem: (err as Error).message, full: first && (err as { status?: number }).status === 409 });
      } finally {
        aborts.current.delete(item.key);
      }
    },
    [draft],
  );

  const addFiles = useCallback(
    (list: File[]) => {
      const { accepted, skipped } = sortOutFiles(list);
      setNotice(skipped.length ? `Left out ${skipped.length === 1 ? skipped[0] : `${skipped.length} files`}: not audio. Audio files and .zip files of audio work.` : "");
      const items = accepted.map<Upload>((file) => ({ key: ++seq.current, file, state: "waiting", sent: 0, problem: "" }));
      if (!items.length) return;
      setUploads((all) => [...all, ...items]);
      for (const item of items) queue.current = queue.current.then(() => send(item));
    },
    [send],
  );

  const retry = (item: Upload) => {
    cancelled.current.delete(item.key);
    queue.current = queue.current.then(() => send(item));
  };
  /** Takes a row away, stopping its upload if it is still to be sent. */
  const dismiss = (key: number) => {
    cancelled.current.add(key);
    aborts.current.get(key)?.();
    setUploads((all) => all.filter((u) => u.key !== key));
  };

  return { uploads, notice, uploading: uploads.some((u) => u.state !== "failed"), addFiles, retry, dismiss };
}
