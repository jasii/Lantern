import { useRef, useState, type ReactNode } from "react";
import { AiSetupLink, useAi } from "../components/Ai";
import { AiArtMaker } from "../components/AiArtMaker";
import { IMAGE_ACCEPT, type ArtPreview } from "../lib/artApi";
import { pictureName, type CoverChoice, type DraftCover } from "../lib/cardsCreate";
import { usedCover } from "../lib/cardSplit";
import { Sheet } from "./Sheet";

interface PreviewProps {
  choice: CoverChoice;
  cover: DraftCover;
  /** The picture the server holds for the draft, or "". */
  url: string;
  title: string;
}

/** The cover at the card's shape: the picture, a stand-in for a made cover, or an empty frame. */
export function CoverPreview({ choice, cover, url, title }: PreviewProps) {
  const [broken, setBroken] = useState("");
  const used = usedCover(choice, cover);
  if (used === "generated") return <span className="cc-cover-made">{title.trim() || "Your title"}</span>;
  if (used === "none") return <span className="cc-cover-none">No cover</span>;
  // An older server shows one picture: once one is uploaded, the audio's cannot be shown.
  if (used === "embedded" && !cover.embedded && cover.source === "upload") return <span className="cc-cover-none">Picture from the audio</span>;
  const held = used === "ai" ? cover.ai : (cover[used] ?? (cover.available && cover.source === used));
  const src = `${url}&which=${used}`;
  if (!url || broken === src || !held) return <span className="cc-cover-none">No cover</span>;
  return <img src={src} alt={used === "embedded" ? "Cover from the audio" : used === "ai" ? "Cover made with AI" : pictureName(cover)} onError={() => setBroken(src)} />;
}

interface OptionsProps {
  choice: CoverChoice;
  cover: DraftCover;
  /** Some audio file carries a picture. */
  embedded: boolean;
  /** There is a draft to put a picture on. */
  canUpload: boolean;
  busy: boolean;
  onChoose: (choice: CoverChoice) => void;
  onPick: () => void;
  /** Pictures made with AI: whether this person may (the server admin), why not yet, a link to set it up, and the open maker. */
  ai?: { can: boolean; blocked: string; setup?: ReactNode; onMake: () => void; panel?: ReactNode };
}

/** The ways to get a cover, with the one that will be used picked. */
export function CoverOptions({ choice, cover, embedded, canUpload, busy, onChoose, onPick, ai }: OptionsProps) {
  const used = usedCover(choice, cover);
  const uploaded = cover.upload ?? cover.source === "upload";
  const imported = uploaded && !!cover.from;
  const option = (value: Exclude<CoverChoice, "auto">, label: ReactNode, onSelect: () => void, disabled = false, hint = "") => (
    <label className="adm-check">
      <input type="radio" name="cc-cover" checked={used === value} disabled={disabled} onChange={onSelect} />
      <span>{label}{hint && <span className="cc-option-hint">{hint}</span>}</span>
    </label>
  );
  return (
    <fieldset className="cc-box cc-cover-options">
      <legend className="sr-only">Cover</legend>
      {embedded && <div className="cc-option">{option("embedded", "Picture from the audio", () => onChoose("embedded"))}</div>}
      <div className="cc-option">
        {option("upload", pictureName(cover), () => (uploaded ? onChoose("upload") : onPick()), !canUpload || busy)}
        <button type="button" className="back-btn" disabled={!canUpload || busy} onClick={onPick}>
          {busy ? "Sending…" : imported ? "Use your own picture" : uploaded ? "Choose another picture" : "Choose a picture"}
        </button>
      </div>
      {ai && (ai.can || cover.ai) && (
        <div className="cc-option">
          {option("ai", <>Made with AI <span className="cc-kind">AI</span></>, () => (cover.ai ? onChoose("ai") : ai.onMake()), !cover.ai && !!ai.blocked, cover.ai ? (ai.can ? ai.blocked : "") : ai.blocked || "A new picture from the title and description")}
          {cover.ai && ai.can && !ai.panel && <button type="button" className="back-btn" disabled={!!ai.blocked} onClick={ai.onMake}>Make another</button>}
          {ai.can && ai.setup}
          {ai.panel}
        </div>
      )}
      <div className="cc-option">{option("generated", "Just the title", () => onChoose("generated"), false, "The title on a plain colored card")}</div>
      <div className="cc-option">{option("none", "No cover", () => onChoose("none"))}</div>
    </fieldset>
  );
}

/** How a picture is made for this draft. */
export interface CoverMaker {
  generate: (extra: string) => Promise<ArtPreview>;
  apply: (previewId: string) => Promise<void>;
}

export function CoverSheet({ choice, cover, url, title, embedded, canUpload, busy, problem, admin, maker, onChoose, onFile, onClose }: PreviewProps & Omit<OptionsProps, "cover" | "choice" | "onPick" | "ai"> & { problem: string; admin: boolean; maker: CoverMaker; onFile: (file: File) => void; onClose: () => void }) {
  const input = useRef<HTMLInputElement>(null);
  const pictures = useAi("pictures");
  const can = pictures.state !== "none" && admin;
  const [making, setMaking] = useState(false);
  const missing = pictures.state === "off" ? pictures.problem || "Needs a picture service first" : pictures.state === "loading" ? "Checking the AI settings…" : "";
  const blocked = missing || (!canUpload ? "Add audio first" : !title.trim() ? "Give the card a title first" : "");
  const panel = making && can && !blocked ? <AiArtMaker what="cover" opened generate={maker.generate} apply={maker.apply} onOpenChange={setMaking} /> : undefined;
  return (
    <Sheet title="Cover" onClose={onClose}>
      <div className="cc-cover-big">
        <CoverPreview choice={choice} cover={cover} url={url} title={title} />
      </div>
      <input
        ref={input}
        type="file"
        accept={IMAGE_ACCEPT}
        hidden
        tabIndex={-1}
        aria-label="Choose a cover picture"
        onChange={(e) => {
          const file = e.target.files?.[0];
          e.target.value = "";
          if (file) onFile(file);
        }}
      />
      <CoverOptions choice={choice} cover={cover} embedded={embedded} canUpload={canUpload} busy={busy} onChoose={onChoose} onPick={() => input.current?.click()} ai={{ can, blocked, setup: pictures.state === "off" ? <AiSetupLink ai={pictures} /> : undefined, onMake: () => setMaking(true), panel }} />
      {!canUpload && <p className="cc-hint">Add audio first to use your own picture.</p>}
      {problem && <p className="form-error" role="alert">{problem}</p>}
    </Sheet>
  );
}
