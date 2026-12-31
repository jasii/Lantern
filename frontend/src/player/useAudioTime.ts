import { useEffect, useState } from "react";
import type { Track } from "../lib/types";
import { toTrackTime, trackEnd, trackLength } from "./chapters";

const EVENTS = ["timeupdate", "loadedmetadata", "durationchange", "emptied", "seeked"];

/**
 * Position and length of the audio element. Use only in the components that show them. For a chapter track
 * (a slice of a longer file) both are inside the chapter, not the file, and `ready` is false until the audio
 * has loaded enough to know where it is.
 */
export function useAudioTime(audio: HTMLAudioElement, track?: Track) {
  const read = () => {
    const duration = Number.isFinite(audio.duration) ? audio.duration : 0;
    return {
      time: toTrackTime(track, audio.currentTime),
      duration: trackEnd(track) === null ? duration : trackLength(track, duration),
      ready: audio.readyState >= 1,
    };
  };
  const [state, setState] = useState(read);
  useEffect(() => {
    const sync = () => setState(read());
    sync();
    EVENTS.forEach((e) => audio.addEventListener(e, sync));
    return () => EVENTS.forEach((e) => audio.removeEventListener(e, sync));
  }, [audio, track?.startSec, track?.endSec]);
  return state;
}
