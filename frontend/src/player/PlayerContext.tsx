import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { api, jsonBody, withFeatures } from "../lib/api";
import { refusalMessage } from "../lib/childView";
import { parseRest, type Rest } from "../lib/rest";
import type { Card } from "../lib/types";
import { fadedVolume, minutesRemaining, startSleepTimer, storyRemainingMs, type SleepChoice } from "../lib/sleepTimer";
import { previewTheme, savedTheme } from "../lib/theme";
import { isOffline, isNetworkError, reportUnreachable, safeFetch } from "../offline/reachability";
import type { OfflineTracker } from "../offline/tracker";
import { chapterEnded, followsDirectly, isChapter, movedTrack, toFileTime, toTrackTime, trackLength, untilChapterEnd } from "./chapters";
import { saveSpeed, snapSpeed, speedFor } from "./speed";
import { afterTrackEnd, nextRepeat, type RepeatMode } from "./repeat";
import { statusAfterPlayRejection, type PlayerStatus } from "./status";

const HEARTBEAT_MS = 8000;

interface LoadOptions {
  autoplay?: boolean;
  /** Seconds into the track (into the chapter, for a chapter track). */
  position?: number;
  /** Moving on to the chapter that starts where this one ends in the same file: no seek is needed. */
  continuing?: boolean;
}

export type { PlayerStatus };

export interface SleepState {
  choice: SleepChoice;
  /** Whole seconds left, so the screen only updates once a second. */
  secondsLeft: number;
}

interface Player {
  audio: HTMLAudioElement;
  card: Card | null;
  index: number;
  /** Where the current track was asked to start, shown until the audio reports its own time. */
  startAt: number;
  playing: boolean;
  status: PlayerStatus;
  volume: number;
  speed: number;
  sleep: SleepState | null;
  /** Repeat for the loaded card: off, the whole card or one track. Starting another card resets it. */
  repeat: RepeatMode;
  /** Friendly text when the server refused this book for a child (story lock, curated shelf); cleared by the next load. */
  refusal: string | null;
  load: (card: Card, index: number, options?: LoadOptions) => void;
  toggle: () => void;
  /** Reload the current track after a failed load and play it from where it stopped. */
  retry: () => void;
  previous: () => void;
  next: () => void;
  setVolume: (percent: number) => void;
  setSpeed: (speed: number) => void;
  /** Moves to a position in the current track (seconds into the chapter, for a chapter track). */
  seek: (seconds: number) => void;
  /** Counts down, fades the volume over the last minute and shows the Night theme. Starting again replaces the timer. */
  startSleep: (choice: SleepChoice) => void;
  /** Stops the timer and puts the theme and volume back. */
  cancelSleep: () => void;
  /** Off, then the whole card, then the track, then off. */
  cycleRepeat: () => void;
  /** The loaded card's tracks were saved in a new order (`order[i]` is the old number of the i-th): load it again at the
   * same track, playing or paused as it was, or stop when that track can't be told. */
  reordered: (card: Card, order: readonly number[]) => void;
  /** Ends playback and empties the player. Resolves once the server has the last position. */
  stop: () => Promise<void>;
}

const Context = createContext<Player | null>(null);

export function usePlayer() {
  const player = useContext(Context);
  if (!player) throw new Error("usePlayer needs a PlayerProvider");
  return player;
}

interface Props {
  /** Ask the server why a track failed to load, in case a book was refused (children with a story lock or shelf). */
  probeRefusals?: boolean;
  maxVolume: number;
  onCardFinished: (slug: string) => void;
  /** The server says this kid may not listen now (quiet hours or the daily limit). */
  onRest?: (rest: Rest) => void;
  /** Rules and listening record for when the server cannot be reached. Adults are never held back. */
  offline?: OfflineTracker | null;
  children: ReactNode;
}

export function PlayerProvider({ probeRefusals = false, maxVolume, onCardFinished, onRest, offline = null, children }: Props) {
  const [audio] = useState(() => Object.assign(new Audio(), { preload: "metadata" }));
  const [sessionId] = useState(() => `web-${Math.random().toString(36).slice(2, 10)}`);
  const [current, setCurrent] = useState<{ card: Card | null; index: number; startAt: number }>({ card: null, index: 0, startAt: 0 });
  const [playing, setPlaying] = useState(false);
  const [status, setStatus] = useState<PlayerStatus>("idle");
  const [volume, setVolumeState] = useState(() => Math.min(85, maxVolume));
  const [speed, setSpeedState] = useState(1);
  const [sleep, setSleep] = useState<SleepState | null>(null);
  const [refusal, setRefusal] = useState<string | null>(null);
  const [repeat, setRepeat] = useState<RepeatMode>("off");
  const repeatRef = useRef(repeat);
  repeatRef.current = repeat;
  // True while an end-of-story sleep timer runs: it wins over repeat.
  const storyTimer = useRef(false);
  const stopTicking = useRef<(() => void) | null>(null);
  const fade = useRef(1);
  const volumeRef = useRef(volume);
  volumeRef.current = volume;
  // Audio events read this, so they never see a stale card.
  const now = useRef(current);
  // Set once the end of the track has been handled, so the chapter timer and the `ended` event do not both act.
  const ending = useRef(false);

  const applySpeed = useCallback(
    (card: Card | null) => {
      const rate = speedFor(card);
      audio.preservesPitch = true;
      audio.defaultPlaybackRate = rate;
      audio.playbackRate = rate;
      setSpeedState(rate);
    },
    [audio],
  );

  // A rejected play() is either a blocked autoplay (not an error) or a track that can't load.
  const playAudio = useCallback(() => {
    audio.play().catch((err: unknown) => setStatus(statusAfterPlayRejection(err)));
  }, [audio]);

  const load = useCallback<Player["load"]>(
    (card, index, { autoplay = false, position = 0, continuing = false } = {}) => {
      const track = card.tracks[index];
      if (!track) return;
      // Repeat belongs to the loaded card: another card starts with it off, another track of the same card keeps it.
      if (now.current.card?.slug !== card.slug) setRepeat("off");
      now.current = { card, index, startAt: position };
      ending.current = false;
      setRefusal(null);
      setCurrent(now.current);

      // A chapter track is a slice of a file: the file is set once and each chapter is a seek inside it.
      const fileTime = toFileTime(track, position);
      if (audio.getAttribute("src") !== track.audioUrl) {
        setStatus(autoplay ? "loading" : "idle");
        audio.src = track.audioUrl;
        if (fileTime > 0) {
          audio.addEventListener("loadedmetadata", () => (audio.currentTime = fileTime), { once: true });
        }
      } else if (!continuing && (isChapter(track) || position > 0)) {
        audio.currentTime = fileTime;
      }
      applySpeed(card);
      if (autoplay) playAudio();
    },
    [audio, applySpeed, playAudio],
  );

  const step = useCallback(
    (delta: number) => {
      const { card, index } = now.current;
      if (!card) return;
      const length = card.tracks.length;
      load(card, (index + delta + length) % length, { autoplay: !audio.paused });
    },
    [audio, load],
  );

  const retry = useCallback(() => {
    if (!now.current.card) return;
    const resumeAt = audio.currentTime || 0;
    setStatus("loading");
    audio.load();
    if (resumeAt > 0) audio.addEventListener("loadedmetadata", () => (audio.currentTime = resumeAt), { once: true });
    playAudio();
  }, [audio, playAudio]);

  const toggle = useCallback(() => {
    if (!audio.src) return;
    if (audio.error) retry();
    else if (audio.paused) {
      // A chapter that has played to its mark starts again from its beginning.
      const { card, index } = now.current;
      const track = card?.tracks[index];
      if (chapterEnded(track, audio.currentTime)) audio.currentTime = toFileTime(track, 0);
      playAudio();
    } else audio.pause();
  }, [audio, playAudio, retry]);

  const previous = useCallback(() => {
    const { card, index } = now.current;
    if (!card) return;
    const track = card.tracks[index];
    if (toTrackTime(track, audio.currentTime) > 3) audio.currentTime = toFileTime(track, 0);
    else step(-1);
  }, [audio, step]);

  const seek = useCallback(
    (seconds: number) => {
      const { card, index } = now.current;
      audio.currentTime = toFileTime(card?.tracks[index], seconds);
    },
    [audio],
  );

  const next = useCallback(() => step(1), [step]);

  const setVolume = useCallback((percent: number) => setVolumeState(Math.max(0, Math.min(maxVolume, percent))), [maxVolume]);

  useEffect(() => {
    audio.volume = fadedVolume(volume, fade.current);
  }, [audio, volume]);

  // Back to the chosen volume and the saved theme, whether the timer ended or was cancelled.
  const cancelSleep = useCallback(() => {
    stopTicking.current?.();
    stopTicking.current = null;
    fade.current = 1;
    storyTimer.current = false;
    audio.volume = fadedVolume(volumeRef.current, 1);
    previewTheme(savedTheme());
    setSleep(null);
  }, [audio]);
  const cancelSleepRef = useRef(cancelSleep);
  cancelSleepRef.current = cancelSleep;

  const startSleep = useCallback(
    (choice: SleepChoice) => {
      stopTicking.current?.();
      const startedAt = Date.now();
      const remaining = () => {
        if (choice !== "story") return minutesRemaining(startedAt, choice, Date.now());
        const { card, index } = now.current;
        if (!card) return 0;
        return storyRemainingMs(card.tracks.map((t) => t.duration || 0), index, toTrackTime(card.tracks[index], audio.currentTime || 0), audio.playbackRate);
      };
      previewTheme("night");
      storyTimer.current = choice === "story";
      stopTicking.current = startSleepTimer({
        remaining,
        onTick: ({ remainingMs, factor }) => {
          fade.current = factor;
          audio.volume = fadedVolume(volumeRef.current, factor);
          const secondsLeft = Math.ceil(remainingMs / 1000);
          setSleep((s) => (s && s.choice === choice && s.secondsLeft === secondsLeft ? s : { choice, secondsLeft }));
        },
        onEnd: () => {
          audio.pause();
          cancelSleepRef.current();
        },
      });
    },
    [audio],
  );

  const setSpeed = useCallback(
    (rate: number) => {
      const { card } = now.current;
      if (!card) return;
      saveSpeed(card, snapSpeed(rate));
      applySpeed(card);
    },
    [applySpeed],
  );

  const cycleRepeat = useCallback(() => setRepeat(nextRepeat), []);

  const reordered = useCallback<Player["reordered"]>(
    (next, order) => {
      const { card, index, startAt } = now.current;
      if (card?.slug !== next.slug) return;
      const found = movedTrack(card.tracks[index], next, order);
      if (found >= 0) return load(next, found, { autoplay: !audio.paused, position: audio.readyState ? toTrackTime(card.tracks[index], audio.currentTime) : startAt });
      // Nothing is saved: the place would go under a number that now means another track.
      void stopRef.current(false);
    },
    [audio, load],
  );

  // Set by the audio effect below, which owns the heartbeat.
  const stopRef = useRef<(save?: boolean) => Promise<void>>(async () => {});
  const stop = useCallback(() => stopRef.current(), []);

  const finished = useRef(onCardFinished);
  finished.current = onCardFinished;
  const probeRef = useRef(probeRefusals);
  probeRef.current = probeRefusals;
  const restRef = useRef(onRest);
  restRef.current = onRest;
  const offlineRef = useRef(offline);
  offlineRef.current = offline;

  useEffect(() => {
    let timer: number | undefined;

    const heartbeat = async (state: "playing" | "paused"): Promise<void> => {
      const { card, index } = now.current;
      const track = card?.tracks[index];
      if (!card || !track) return;
      const length = trackLength(track, audio.duration);
      const here = toTrackTime(track, audio.currentTime || 0);
      const init = jsonBody("POST", {
        session_id: sessionId,
        card_slug: card.slug,
        card_title: card.card?.Title || card.archiveName,
        track_num: track.num,
        track_title: track.title,
        position_sec: here,
        duration_sec: length,
        state,
        client_name: "Web",
      });
      // Without a connection the listening is kept on this device and sent when the server is back.
      const recordOffline = () => offlineRef.current?.tick(card.slug, track.num, here, state === "playing", length);
      if (navigator.onLine === false) {
        recordOffline();
        return;
      }
      await safeFetch("/api/streams/heartbeat", { credentials: "same-origin", ...init, headers: withFeatures(init.headers) })
        .then(async (res) => {
          reportUnreachable(false);
          if (res.status === 404) {
            // The book is not shared with this household (any more): stop, with words a child can read.
            audio.pause();
            setRefusal("This book isn't available to you any more. Ask a grown-up.");
            return;
          }
          if (res.status !== 403) return;
          const body = await res.json().catch(() => null);
          const rest = parseRest(body);
          if (!rest) {
            const refused = refusalMessage(body?.detail);
            if (refused) {
              audio.pause();
              setRefusal(refused);
            }
            return;
          }
          audio.pause();
          restRef.current?.(rest);
        })
        .catch((err: unknown) => {
          if (!isNetworkError(err)) return;
          reportUnreachable(true);
          recordOffline();
          checkOffline();
        });
    };
    const stopTimer = () => window.clearInterval(timer);
    const beat = () => {
      if (navigator.onLine === false) checkOffline();
      heartbeat(audio.paused ? "paused" : "playing");
    };

    // Offline, the child's rules come from the last manifest: quiet hours, the daily limit, and how old it is.
    const checkOffline = () => {
      const tracker = offlineRef.current;
      if (!tracker || !isOffline() || audio.paused) return;
      const verdict = tracker.verdict();
      if (verdict.kind === "allowed") return;
      audio.pause();
      if (verdict.kind === "resting") restRef.current?.({ reason: verdict.reason, until: verdict.until.toISOString() });
      else setRefusal("Connect to the internet to keep listening.");
    };

    // The end of the track, from the `ended` event or, for a chapter, the moment the audio reaches its mark.
    const trackEnded = () => {
      if (ending.current) return;
      ending.current = true;
      const { card, index } = now.current;
      const after = card ? afterTrackEnd(repeatRef.current, index, card.tracks.length, storyTimer.current) : ({ kind: "finish" } as const);
      if (card && after.kind === "play") {
        // The same track again is a seek to its start (or a restart of the ended file); the next one may follow in the same file.
        const next = card.tracks[after.index];
        load(card, after.index, { autoplay: true, continuing: after.index === index + 1 && followsDirectly(card.tracks[index], next) });
        return;
      }
      audio.pause();
      stopTimer();
      cancelSleepRef.current(); // the story is over, so an end-of-story timer is too
      if (card && after.kind === "finish") finished.current(card.slug);
      endStream();
    };

    const endStream = () =>
      safeFetch("/api/streams/stop", { credentials: "same-origin", ...jsonBody("POST", { session_id: sessionId }) }).then(() => {}, () => {});

    stopRef.current = async (save = true) => {
      if (!now.current.card) return;
      stopTimer();
      window.clearTimeout(endTimer);
      // The position is read before the player is emptied; the pause event that follows finds no card and sends nothing.
      const saved = !save || audio.paused ? Promise.resolve() : heartbeat("paused");
      now.current = { card: null, index: 0, startAt: 0 };
      setCurrent(now.current);
      cancelSleepRef.current();
      setRefusal(null);
      setRepeat("off");
      setPlaying(false);
      setStatus("idle");
      audio.pause();
      // Without a src, load() drops the file and its download without an error event.
      audio.removeAttribute("src");
      audio.load();
      await saved;
      // Something else may have started meanwhile; it uses the same session.
      if (!now.current.card) await endStream();
    };

    // timeupdate is too coarse to stop on a chapter mark, so a timer is set for the moment it is reached.
    let endTimer: number | undefined;
    const watchChapterEnd = () => {
      window.clearTimeout(endTimer);
      const { card, index } = now.current;
      const track = card?.tracks[index];
      if (!track || audio.paused || ending.current) return;
      if (chapterEnded(track, audio.currentTime)) {
        trackEnded();
        return;
      }
      const left = untilChapterEnd(track, audio.currentTime);
      if (left !== null) endTimer = window.setTimeout(watchChapterEnd, Math.max(10, (left / (audio.playbackRate || 1)) * 1000));
    };

    const syncMediaSession = () => {
      if (!("mediaSession" in navigator)) return;
      const { card, index } = now.current;
      const track = card?.tracks[index];
      const length = trackLength(track, audio.duration);
      if (!track || !(length > 0)) return;
      try {
        navigator.mediaSession.setPositionState({
          duration: length,
          playbackRate: audio.playbackRate || 1,
          position: Math.min(length, toTrackTime(track, audio.currentTime || 0)),
        });
      } catch {
        // some browsers reject a position they cannot place; the next update corrects it
      }
    };

    const handlers: Record<string, () => void> = {
      play: () => {
        ending.current = false;
        checkOffline();
        watchChapterEnd();
        setPlaying(true);
        setStatus((s) => (audio.readyState >= 3 ? "playing" : s === "error" ? s : "loading"));
        stopTimer();
        beat();
        timer = window.setInterval(beat, HEARTBEAT_MS);
      },
      waiting: () => setStatus("loading"),
      playing: () => setStatus("playing"),
      canplay: () => setStatus((s) => (s === "loading" ? (audio.paused ? "paused" : "playing") : s)),
      error: () => {
        setPlaying(false);
        setStatus("error");
        // The audio element hides the HTTP status, so ask the server whether this is a rest, not a broken file.
        api("/api/auth/me")
          .then((res) => (res.ok ? res.json() : null))
          .then((data) => {
            const rest = parseRest(data?.user?.rest);
            if (rest) restRef.current?.(rest);
          })
          .catch(() => {});
        // The same hidden status can be a refusal about which books this child may play.
        const url = now.current.card?.tracks[now.current.index]?.audioUrl;
        if (url && probeRef.current) {
          safeFetch(url, { credentials: "same-origin", headers: { Range: "bytes=0-0" } })
            .then(async (res) => {
              if (res.status === 404) return "This book isn't available to you any more. Ask a grown-up.";
              if (res.status === 403) return refusalMessage((await res.json().catch(() => null))?.detail);
              void res.body?.cancel().catch(() => {}); // a 206 body is not needed
              return null;
            })
            .then((refused) => refused && setRefusal(refused))
            .catch(() => {});
        }
      },
      pause: () => {
        window.clearTimeout(endTimer);
        setPlaying(false);
        if (!now.current.card) return; // stopped
        setStatus((s) => (s === "error" || audio.ended ? s : "paused"));
        heartbeat("paused");
        stopTimer();
      },
      timeupdate: () => {
        watchChapterEnd();
        syncMediaSession();
      },
      seeked: () => {
        watchChapterEnd();
        syncMediaSession();
      },
      ratechange: () => {
        watchChapterEnd();
        syncMediaSession();
      },
      loadedmetadata: () => {
        syncMediaSession();
        const rate = speedFor(now.current.card);
        if (audio.playbackRate !== rate) applySpeed(now.current.card);
      },
      ended: trackEnded,
    };

    Object.entries(handlers).forEach(([event, fn]) => audio.addEventListener(event, fn));
    return () => {
      Object.entries(handlers).forEach(([event, fn]) => audio.removeEventListener(event, fn));
      stopTimer();
      window.clearTimeout(endTimer);
    };
  }, [audio, sessionId, load, applySpeed]);

  // Signing out unmounts the player; don't leave audio running behind the sign-in screen.
  useEffect(() => () => {
    stopTicking.current?.();
    previewTheme(savedTheme());
    audio.pause();
  }, [audio]);

  // Lock screen and media keys: the title, cover and controls of the current track (the chapter, for a chapter track).
  const controls = useRef({ toggle, previous, next, seek });
  controls.current = { toggle, previous, next, seek };
  useEffect(() => {
    if (!("mediaSession" in navigator)) return;
    const track = current.card?.tracks[current.index];
    if (!current.card || !track) {
      navigator.mediaSession.metadata = null;
      return;
    }
    const cover = current.card.coverUrl;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title,
      artist: current.card.card?.Author || "",
      album: current.card.card?.Title || current.card.archiveName,
      artwork: cover ? [{ src: new URL(cover, window.location.href).href }] : [],
    });
  }, [current.card, current.index]);

  useEffect(() => {
    if (!("mediaSession" in navigator)) return;
    const jump = (delta: number) => {
      const { card, index } = now.current;
      const track = card?.tracks[index];
      const here = toTrackTime(track, audio.currentTime || 0);
      controls.current.seek(Math.max(0, Math.min(trackLength(track, audio.duration), here + delta)));
    };
    const actions: [MediaSessionAction, MediaSessionActionHandler][] = [
      ["play", () => audio.paused && controls.current.toggle()],
      ["pause", () => audio.pause()],
      ["previoustrack", () => controls.current.previous()],
      ["nexttrack", () => controls.current.next()],
      ["seekto", (d) => typeof d.seekTime === "number" && controls.current.seek(d.seekTime)],
      ["seekbackward", (d) => jump(-(d.seekOffset ?? 15))],
      ["seekforward", (d) => jump(d.seekOffset ?? 30)],
    ];
    for (const [name, handler] of actions) {
      try {
        navigator.mediaSession.setActionHandler(name, handler);
      } catch {
        // an action this browser does not offer
      }
    }
    return () => {
      for (const [name] of actions) {
        try {
          navigator.mediaSession.setActionHandler(name, null);
        } catch {
          // as above
        }
      }
    };
  }, [audio]);

  const value = useMemo<Player>(
    () => ({ audio, ...current, playing, status, volume, speed, sleep, repeat, refusal, load, toggle, retry, previous, next, seek, setVolume, setSpeed, startSleep, cancelSleep, cycleRepeat, reordered, stop }),
    [audio, current, playing, status, volume, speed, sleep, repeat, refusal, load, toggle, retry, previous, next, seek, setVolume, setSpeed, startSleep, cancelSleep, cycleRepeat, reordered, stop],
  );

  return <Context.Provider value={value}>{children}</Context.Provider>;
}

const nothing = () => {};

/** A player that never plays, for showing the controls as a picture. */
export function PreviewPlayer({ card, index, startAt, children }: { card: Card; index: number; startAt: number; children: ReactNode }) {
  const value = useMemo<Player>(
    () => ({
      audio: new Audio(),
      card,
      index,
      startAt,
      playing: true,
      status: "idle",
      volume: 60,
      speed: 1,
      sleep: null,
      repeat: "off",
      refusal: null,
      load: nothing,
      toggle: nothing,
      retry: nothing,
      previous: nothing,
      next: nothing,
      setVolume: nothing,
      setSpeed: nothing,
      seek: nothing,
      startSleep: nothing,
      cancelSleep: nothing,
      cycleRepeat: nothing,
      reordered: nothing,
      stop: async () => {},
    }),
    [card, index, startAt],
  );
  return <Context.Provider value={value}>{children}</Context.Provider>;
}
