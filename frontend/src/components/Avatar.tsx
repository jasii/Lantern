import { useEffect, useState, type CSSProperties } from "react";
import { kidColor, kidGlyph, symbolsOf, type Kid } from "../lib/family";

type Look = Pick<Kid, "username" | "avatar" | "color"> & { avatarUrl?: string | null };

interface Props {
  who: Look;
  /** Circle size: the picker's large one, a list row (sm), a chip (xs), or filling its parent. */
  size?: "lg" | "sm" | "xs" | "fill";
  /** Overrides the circle colour behind the emoji or letter. */
  background?: string;
  className?: string;
}

/** The emoji or letters inside a circle: two or three are drawn smaller, so they fit side by side. */
export function Glyphs({ text }: { text: string }) {
  return <span className={`glyphs glyphs-${symbolsOf(text).length}`}>{text}</span>;
}

/** A person's circle: their photo, else their emoji, else the first letter on their colour. */
export function Avatar({ who, size = "lg", background, className = "" }: Props) {
  const [failed, setFailed] = useState(false);
  useEffect(() => setFailed(false), [who.avatarUrl]);
  const photo = who.avatarUrl && !failed ? who.avatarUrl : null;
  const style: CSSProperties | undefined = size === "fill" ? undefined : { background: background ?? kidColor(who) };
  return (
    <span className={`who-circle who-circle-${size} ${className}`.trim()} style={style} aria-hidden="true">
      {photo ? <img className="avatar-img" src={photo} alt="" onError={() => setFailed(true)} /> : <Glyphs text={kidGlyph(who)} />}
    </span>
  );
}
