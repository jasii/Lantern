import type { ReactNode } from "react";
import { CardLink, Empty, Meters, Panel, Table, Tiles } from "./bits";
import { bytes, capital, count, duration, longDuration } from "./format";
import { langName } from "./languages";
import { MissingDetailsPanel } from "./MissingDetails";
import type { CardRef, LibraryStats } from "./types";

const Num = ({ children }: { children: ReactNode }) => <td className="adm-num">{children}</td>;

function CardList({ items, note }: { items: CardRef[]; note: (c: CardRef) => string }) {
  if (!items.length) return <Empty>None.</Empty>;
  return (
    <ol className="adm-top">
      {items.map((c) => (
        <li key={c.slug}>
          <div>
            <strong><CardLink slug={c.slug} title={c.title} /></strong>
            <span>{note(c)}</span>
          </div>
        </li>
      ))}
    </ol>
  );
}

export function LibraryTab({ data: d, onEdited }: { data?: LibraryStats; onEdited: () => void }) {
  if (!d) return null;
  const t = d.totals;
  const lengthNote = (c: CardRef) => `${duration(c.duration)} · ${count(c.tracks, "track")}`;
  const cardMeters = (rows: { label: string; cards: number; duration: number }[]) => (
    <Meters rows={rows.map((r) => ({ label: r.label, value: r.cards, text: count(r.cards, "card"), hint: longDuration(r.duration) }))} />
  );
  const problems: [string, CardRef[]][] = (
    [
      ["Missing audio", d.problems.missingAudio],
      ["No length", d.problems.zeroDuration],
      ["No cover art", d.problems.missingCover],
    ] as [string, CardRef[]][]
  ).filter(([, items]) => items.length);

  return (
    <>
      <Tiles
        items={[
          ["Cards", t.cards.toLocaleString(), d.recent ? `${d.recent.last7} added in 7 days, ${d.recent.last30} in 30` : ""],
          ["Total length", longDuration(t.duration), `Average ${duration(t.avgDuration)} a card`],
          ["Size on disk", bytes(t.size), t.cards ? `About ${bytes(t.size / t.cards)} a card` : ""],
          ["Tracks", t.tracks.toLocaleString(), t.cards ? `About ${Math.round(t.tracks / t.cards)} a card` : ""],
          ["In collections", d.collections.cardsIn.toLocaleString(), `${count(d.collections.count, "collection")}, ${d.collections.cardsOut.toLocaleString()} cards in none`],
        ]}
      />
      <div className="adm-grid">
        <Panel title="Categories">{cardMeters(d.categories.map((c) => ({ ...c, label: capital(c.name) })))}</Panel>
        <Panel title="Languages">{cardMeters(d.languages.map((l) => ({ ...l, label: langName(l.code) })))}</Panel>
        {!!d.missingDetails?.length && (
          <MissingDetailsPanel cards={d.missingDetails} categories={d.categories.map((c) => c.name)} languages={d.languages.map((l) => l.code)} onSaved={onEdited} />
        )}
        <Panel title="Category details" className="adm-wide">
          <Table head={<><th>Category</th><th className="adm-num">Cards</th><th className="adm-num">Tracks</th><th className="adm-num">Length</th><th className="adm-num">Size</th></>}>
            {d.categories.map((c) => (
              <tr key={c.name}>
                <td>{capital(c.name)}</td>
                <Num>{c.cards.toLocaleString()}</Num>
                <Num>{c.tracks.toLocaleString()}</Num>
                <Num>{longDuration(c.duration)}</Num>
                <Num>{bytes(c.size)}</Num>
              </tr>
            ))}
          </Table>
        </Panel>
        <Panel title="Category by language" className="adm-wide">
          <Table head={<><th>Category</th>{d.languages.map((l) => <th key={l.code} className="adm-num">{langName(l.code)}</th>)}</>}>
            {d.categories.map((c) => (
              <tr key={c.name}>
                <td>{capital(c.name)}</td>
                {d.languages.map((l) => (
                  <Num key={l.code}>{d.matrix[c.name]?.[l.code]?.toLocaleString() || "–"}</Num>
                ))}
              </tr>
            ))}
          </Table>
        </Panel>
        <Panel title="Card length">{cardMeters(d.buckets)}</Panel>
        <Panel title="Longest cards"><CardList items={d.longest} note={lengthNote} /></Panel>
        <Panel title="Shortest cards"><CardList items={d.shortest} note={lengthNote} /></Panel>
        <Panel title="Problems">
          {problems.length ? (
            problems.map(([label, items]) => (
              <div key={label}>
                <h3 className="adm-sub">{label} ({items.length})</h3>
                <CardList items={items.slice(0, 20)} note={(c) => count(c.tracks, "track")} />
              </div>
            ))
          ) : (
            <Empty>Every card has audio, a length and cover art.</Empty>
          )}
        </Panel>
      </div>
    </>
  );
}
