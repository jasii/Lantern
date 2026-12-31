import { useState, type DragEvent, type ReactNode } from "react";
import type { CardsPage } from "../app/route";
import { filesFromDrop } from "../upload/files";
import { RowBody } from "./rows";

interface Props {
  /** The pages this person has. */
  allowed: readonly CardsPage[];
  admin: boolean;
  /** Files dropped on the Files row. */
  onFiles: (files: File[]) => void;
  onPage: (page: CardsPage) => void;
  /** The "Finished card files" row, which opens in place. */
  archive?: ReactNode;
  /** The server has YouTube set up. */
  youtube?: boolean;
}

/** "New card from" and "More" on the Cards start page. */
export function StartRows({ allowed, admin, onFiles, onPage, archive, youtube = false }: Props) {
  const [over, setOver] = useState(false);

  const drop = (e: DragEvent) => {
    e.preventDefault();
    setOver(false);
    filesFromDrop(e.dataTransfer, () => true).then((files) => files.length && onFiles(files));
  };

  const link = (page: CardsPage, icon: "stories" | "podcast" | "youtube" | "shelf" | "card" | "print", title: string, hint: string) =>
    allowed.includes(page) && (
      <li>
        <a className="cc-row" href={`#/cards/${page}`} onClick={(e) => (e.preventDefault(), onPage(page))}>
          <RowBody icon={icon} title={title} hint={hint} />
        </a>
      </li>
    );

  return (
    <>
      <section className="cc-group" aria-labelledby="cc-new-title">
        <h2 id="cc-new-title" className="cc-group-title">New card from</h2>
        <ul className="cc-box">
          {allowed.includes("create") && (
            <li>
              <a className={`cc-row${over ? " is-over" : ""}`} href="#/cards/create" onClick={(e) => (e.preventDefault(), onPage("create"))} onDragOver={(e) => (e.preventDefault(), setOver(true))} onDragLeave={() => setOver(false)} onDrop={drop}>
                <RowBody icon="files" title="Files" hint="Audio files or a .zip" />
              </a>
            </li>
          )}
          {link("sources", "stories", "Free stories", "Public-domain audiobooks")}
          {link("podcasts", "podcast", "Podcasts", "Pick episodes")}
          {youtube && link("youtube", "youtube", "YouTube", "Paste a link")}
          {link("import", "shelf", "Audiobookshelf", "One book or many")}
          {link("original", "card", "An original card", "Save a book from a card you own")}
        </ul>
      </section>
      {admin && (
        <section className="cc-group" aria-labelledby="cc-more-title">
          <h2 id="cc-more-title" className="cc-group-title">More</h2>
          <ul className="cc-box">
            {link("print", "print", "Print card covers", "A sheet to cut out")}
            {archive && <li>{archive}</li>}
          </ul>
        </section>
      )}
    </>
  );
}
