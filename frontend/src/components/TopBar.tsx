import type { View } from "../app/route";
import type { Navigate } from "../app/useRouter";
import { useEffect, useRef, useState } from "react";
import { createLongPress } from "../lib/longPress";
import type { Recap } from "../recap/useRecap";
import type { User } from "../lib/types";
import { StarIcon } from "./Icons";
import type { NavAccess } from "../lib/households";
import { navItems, navPatch } from "./navItems";
import { UserMenu } from "./UserMenu";

interface Props {
  view: View;
  navigate: Navigate;
  nowPlayingSlug: string;
  access: NavAccess;
  /** Cards waiting for the server admin, shown on the way to Cards. */
  waiting?: number;
  user: User;
  kidLocked: boolean;
  onToggleLock: () => void;
  onSwitch?: () => void;
  /** Set in kid mode when a parent can unlock: long-press the logo or use the Parent button. */
  onParentUnlock?: () => void;
  recap: Recap;
  /** A story-locked child has nowhere else to go, so the links are left out. */
  hideNav?: boolean;
}

export function TopBar({ recap, nowPlayingSlug, view, navigate, access, waiting = 0, onParentUnlock, hideNav, ...menu }: Props) {
  // One press for the bar's life, so a re-render during the hold doesn't cancel it; it calls the newest callback.
  const latestUnlock = useRef(onParentUnlock);
  latestUnlock.current = onParentUnlock;
  const [longPress] = useState(() => createLongPress(() => latestUnlock.current?.()));
  const press = onParentUnlock ? longPress : null;
  useEffect(() => () => longPress.cancel(), [longPress]);
  useEffect(() => {
    if (!onParentUnlock) longPress.cancel();
  }, [onParentUnlock, longPress]);

  return (
    <header className="topbar">
      <a
        className="brand brand-link"
        href="/"
        aria-label="Lantern, back to the library"
        onPointerDown={press?.start}
        onPointerUp={press?.cancel}
        onPointerLeave={press?.cancel}
        onPointerCancel={press?.cancel}
        onKeyDown={press?.reset}
        onContextMenu={press ? (e) => e.preventDefault() : undefined}
        onClick={(e) => {
          e.preventDefault();
          // The press that opened the unlock must not also count as a tap on the logo.
          if (press?.consumeFired()) return;
          navigate({ view: "library" });
          window.scrollTo({ top: 0, behavior: "smooth" });
        }}
      >
        <img src="/assets/icon.svg" alt="" className="brand-icon" />
        <span className="brand-wordmark" aria-hidden="true">Lantern</span>
      </a>

      {!hideNav && <nav className="topbar-nav" aria-label="Main">
        {navItems(access, !!nowPlayingSlug).map(({ target, label }) => (
          <button
            key={target}
            type="button"
            className="topbar-link"
            aria-current={view === target ? "page" : undefined}
            onClick={() => navigate(navPatch(target, view, nowPlayingSlug))}
          >
            {label}
            {target === "cards" && waiting > 0 && <> <span className="adm-badge">{waiting}<span className="sr-only"> waiting</span></span></>}
          </button>
        ))}
      </nav>}

      {!hideNav && recap.status?.show && (
        <div className="recap-pill">
          <button type="button" className="recap-pill-open" onClick={recap.open}>
            <StarIcon />
            <span className="recap-pill-long">Your {recap.status.year} Recap</span>
            <span className="recap-pill-short">Recap</span>
          </button>
          <button type="button" className="recap-pill-x" aria-label="Hide Recap button" onClick={recap.dismiss}>
            &times;
          </button>
        </div>
      )}

      {!hideNav && onParentUnlock && (
        <button type="button" className="parent-unlock-btn" onClick={onParentUnlock}>
          Parent
        </button>
      )}

      <UserMenu
        {...menu}
        view={view}
        access={access}
        waiting={waiting}
        onOpen={(target) => {
          navigate(navPatch(target, view, nowPlayingSlug));
          window.scrollTo(0, 0);
        }}
      />
    </header>
  );
}
