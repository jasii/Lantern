import { CardLink, Cover, FamilyLinks, PersonLink, Table } from "./bits";
import { STATUS } from "./charts";
import { useAdmin } from "./context";
import { familyText } from "../lib/people";
import { duration, when } from "./format";
import type { Play } from "./types";

export function PlaysTable({ plays, showPerson = true }: { plays: Play[]; showPerson?: boolean }) {
  const { openCard } = useAdmin();
  return (
    <Table
      className="adm-plays"
      head={
        <>
          <th>Card</th>
          {showPerson && <th>Person</th>}
          <th className="adm-opt">App</th>
          <th className="adm-num">Listened</th>
          <th>Progress</th>
        </>
      }
    >
      {plays.map((p, i) => {
        const percent = p.progress === null ? null : Math.round(p.progress * 100);
        return (
          <tr key={i}>
            <td>
              <div className={`adm-card-cell${p.inLibrary ? " adm-open" : ""}`} onClick={p.inLibrary ? () => openCard(p.slug) : undefined}>
                <Cover url={p.coverUrl} />
                <div>
                  <strong>{p.inLibrary ? <CardLink slug={p.slug} title={p.title} /> : p.title}</strong>
                  <span>{when(p.startedAt)}</span>
                </div>
              </div>
            </td>
            {showPerson && (
              <td>
                <PersonLink id={p.userId} name={p.username} />
                {familyText(p.families) && <span className="adm-sub"><FamilyLinks families={p.families} personId={p.userId} /></span>}
              </td>
            )}
            <td className="adm-opt" title={p.ip}>
              {p.client}
              <span className="adm-sub">{p.device || p.ip}</span>
            </td>
            <td className="adm-num">
              {p.estimated && <span title="Estimated from older logs">~</span>}
              {duration(p.listenSec)}
            </td>
            <td className="adm-progress">
              {percent === null ? (
                <span className="adm-muted">Card removed</span>
              ) : (
                <>
                  <div className="adm-meter-text"><span>{STATUS[p.status].label}</span><b>{percent}%</b></div>
                  <div className="adm-bar"><i style={{ width: `${percent}%` }} /></div>
                </>
              )}
            </td>
          </tr>
        );
      })}
    </Table>
  );
}
