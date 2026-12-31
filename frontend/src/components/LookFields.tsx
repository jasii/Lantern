import type { ReactNode } from "react";
import { cleanGlyphs, kidColor } from "../lib/family";
import { Avatar } from "./Avatar";
import { ColorPicker } from "./ColorPicker";

interface Props {
  name: string;
  avatar: string;
  onAvatar: (avatar: string) => void;
  /** The chosen #rrggbb, or "" for the automatic colour. */
  color: string;
  onColor: (color: string) => void;
  photoUrl: string | null;
  /** The photo buttons, for someone who can have a photo already. */
  children?: ReactNode;
}

/** How a person looks everywhere: emoji, photo and colour, with the circle they make. */
export function LookFields({ name, avatar, onAvatar, color, onColor, photoUrl, children }: Props) {
  const who = { username: name.trim() || "?", avatar, color, avatarUrl: photoUrl };
  return (
    <>
      <div className="adm-field">
        <span>Picture</span>
        <div className="adm-look">
          <Avatar who={who} size="sm" className="look-circle" />
          <input type="text" className="look-emoji" aria-label="Emoji, up to 3" autoComplete="off" placeholder="🦊" value={avatar} onChange={(e) => onAvatar(cleanGlyphs(e.target.value))} />
          {children}
        </div>
        <span className="summary-hint">Up to 3 emoji. Shown on the "Who's listening?" screen.{children && " A photo replaces them."}</span>
      </div>
      <div className="adm-field">
        <span>Color</span>
        <ColorPicker value={color} automatic={kidColor({ username: who.username, color: null })} onChange={onColor} />
      </div>
    </>
  );
}
