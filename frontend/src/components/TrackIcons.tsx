import { useLayoutEffect, useRef, useState, type CSSProperties, type LiHTMLAttributes, type ReactNode } from "react";
import { clearTrackIcon, setTrackIcon, uploadTrackIcon } from "../lib/artApi";
import { canRemoveIcon, canResetTitle, type TrackDraft } from "../lib/cardEdit";
import { moveTo, step } from "../lib/cardOrder";
import type { Card, Track } from "../lib/types";
import { RowHandle, type Moves } from "../cards/RowHandle";
import { useRowDrag } from "../cards/useRowDrag";
import { IconPicker, type IconChoice } from "./IconPicker";

/** The row's three parts, shared with the New card page: number, title box and icon button. `children` go under the box. */
export function IconTitleRow({ num, label, value, placeholder, buttonLabel, picture, tile, onValue, onBlur, onPickIcon, item, end, children }: {
  num: number;
  /** The accessible name of the title box. */
  label: string;
  value: string;
  placeholder: string;
  buttonLabel: string;
  picture?: string;
  /** The number on the tile when there is no picture. */
  tile: number;
  onValue: (next: string) => void;
  onBlur?: () => void;
  onPickIcon: () => void;
  /** For the row itself, and what goes after the icon button. */
  item?: LiHTMLAttributes<HTMLLIElement> & Record<`data-${string}`, string>;
  end?: ReactNode;
  children?: ReactNode;
}) {
  return (
    <li {...item}>
      <span className="track-num" aria-hidden="true">{num}</span>
      <input type="text" className="adm-input track-title-input" maxLength={200} aria-label={label} placeholder={placeholder} value={value} onChange={(e) => onValue(e.target.value)} onBlur={onBlur} />
      <button type="button" className="track-icon-btn" aria-label={buttonLabel} title={buttonLabel} onClick={onPickIcon}>
        {picture ? <img src={picture} alt="" width={32} height={32} loading="lazy" /> : <span aria-hidden="true">{tile}</span>}
        <svg className="track-icon-badge" viewBox="0 0 24 24" width={16} height={16} aria-hidden="true">
          <path d="M4 20l1-4.5L15.5 5a2.1 2.1 0 0 1 3 0l.5.5a2.1 2.1 0 0 1 0 3L8.5 19 4 20z" fill="currentColor" />
        </svg>
      </button>
      {end}
      {children}
    </li>
  );
}

/** One track's number, title box and icon button, with a Reset under the box while the title is not the track's own. */
export function TrackRow({ track, value, onValue, onPickIcon, num = track.num, item, end }: { track: Track; value: string; onValue: (next: string) => void; onPickIcon: () => void; /** Its place in an order not saved yet. */ num?: number; item?: LiHTMLAttributes<HTMLLIElement> & Record<`data-${string}`, string>; end?: ReactNode }) {
  const original = track.originalTitle ?? track.title;
  return (
    <IconTitleRow item={item} end={end} num={num} label={`Title of track ${num}`} value={value} placeholder={original} buttonLabel={`Change icon for ${track.title}`} picture={track.iconUrl} tile={num} onValue={onValue} onPickIcon={onPickIcon}>
      {canResetTitle(track, value) && (
        <button type="button" className="adm-link track-reset" aria-label={`Reset title of track ${num}`} onClick={() => onValue(original)}>Reset</button>
      )}
    </IconTitleRow>
  );
}

/** The tracks as shown, each with its title to edit and its icon to change. `order` lists them by their numbers in an
 * order not saved yet; with `onOrder` each row has a handle to drag. `head` goes above the list. */
export function TrackIcons({ card, titles, onTitles, onChanged, order, onOrder, head }: { card: Card; titles: TrackDraft; onTitles: (next: TrackDraft) => void; onChanged: (next: Card) => void; order?: readonly number[]; onOrder?: (next: number[]) => void; head?: ReactNode }) {
  const [picking, setPicking] = useState<Track | null>(null);
  const [said, setSaid] = useState("");
  const byNum = new Map(card.tracks.map((t) => [t.num, t]));
  const shown = order ? order.flatMap((n) => byNum.get(n) ?? []) : card.tracks;
  const units = shown.map((t) => [String(t.num)]);
  // Moved by key, whose handle keeps the focus.
  const refocus = useRef("");

  const move = (key: string, next: string[] | null) => {
    if (!next || !onOrder) return false;
    onOrder(next.map(Number));
    setSaid(`Track ${next.indexOf(key) + 1} of ${next.length}`);
    return true;
  };
  const { list, dragging, start } = useRowDrag((key, _kind, over) => move(key, moveTo(units, key, over.key, over.after)));
  const moves: Moves = {
    start,
    step: (key, _kind, by) => {
      if (move(key, step(units, key, by))) refocus.current = key;
    },
  };
  useLayoutEffect(() => {
    const key = refocus.current;
    if (!key) return;
    refocus.current = "";
    list.current?.querySelector<HTMLElement>(`:scope > li[data-row="${key}"] .cc-handle`)?.focus();
  });

  const mark = (key: string) => {
    if (dragging?.row === key) return " is-dragged";
    return dragging?.over?.key === key ? (dragging.over.after ? " drop-after" : " drop-before") : "";
  };

  const apply = async (num: number, choice: IconChoice) => {
    const out =
      choice.kind === "library"
        ? await setTrackIcon(card.slug, num, choice.icon.id)
        : choice.kind === "upload"
          ? await uploadTrackIcon(card.slug, num, choice.file)
          : await clearTrackIcon(card.slug, num);
    onChanged(out.card);
  };

  if (!card.tracks.length) return null;
  return (
    <section className="track-icons" aria-label="Tracks">
      <h3>Tracks</h3>
      {head}
      {/* The number column is as wide as this card's longest number, so the boxes line up. */}
      <ol ref={list} className={onOrder ? "is-sortable" : undefined} style={{ "--track-digits": `${String(Math.max(...card.tracks.map((t) => t.num))).length}ch` } as CSSProperties}>
        {shown.map((t, i) => {
          const key = String(t.num);
          const num = order ? i + 1 : t.num;
          return (
            <TrackRow
              key={t.num}
              num={num}
              track={t}
              value={titles[t.num] ?? t.title}
              onValue={(next) => onTitles({ ...titles, [t.num]: next })}
              onPickIcon={() => setPicking(t)}
              item={onOrder ? { className: `cc-track${mark(key)}`, "data-row": key, "data-key": key } : undefined}
              end={onOrder && <RowHandle row={key} unit={key} what={`track ${num}, ${t.title}`} moves={moves} />}
            />
          );
        })}
      </ol>
      {onOrder && <p className="sr-only" role="status">{said}</p>}
      {picking && (
        <IconPicker
          trackTitle={picking.title}
          canRemove={canRemoveIcon(card, picking)}
          restoresOriginal={card.source !== "audiobookshelf"}
          onChoose={(choice) => apply(picking.num, choice)}
          onClose={() => setPicking(null)}
        />
      )}
    </section>
  );
}
