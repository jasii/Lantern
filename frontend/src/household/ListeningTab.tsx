import { useState } from "react";
import { PersonStats } from "../admin/PeopleTab";
import type { Metric } from "../admin/charts";
import { Avatar } from "../components/Avatar";
import type { User } from "../lib/types";
import type { Member } from "./types";

const RANGES: [number, string][] = [[7, "7d"], [30, "30d"], [365, "1y"], [0, "All"]];

interface Props {
  me: User;
  kids: Member[];
}

/** Every adult's own listening and their children's; never another adult's. */
export function ListeningTab({ me, kids }: Props) {
  const [picked, setPicked] = useState(me.id);
  const [days, setDays] = useState(30);
  const [metric, setMetric] = useState<Metric>("plays");
  // A child removed since the last pick falls back to the adult.
  const personId = picked === me.id || kids.some((k) => k.id === picked) ? picked : me.id;
  const people = [
    { id: me.id, name: "You", look: me },
    ...kids.map((k) => ({ id: k.id, name: k.username, look: k })),
  ];

  const segment = <T extends string | number>(label: string, options: [T, string][], value: T, set: (v: T) => void) => (
    <div className="adm-seg" role="group" aria-label={label}>
      {options.map(([key, text]) => (
        <button key={key} type="button" aria-pressed={key === value} onClick={() => set(key)}>{text}</button>
      ))}
    </div>
  );

  return (
    <>
      <div className="adm-bar-row">
        <div className="fam-who" role="group" aria-label="Whose listening">
          {people.map((p) => (
            <button key={p.id} type="button" className="fam-who-chip" aria-pressed={p.id === personId} onClick={() => setPicked(p.id)}>
              <Avatar who={p.look} size="xs" />
              {p.name}
            </button>
          ))}
        </div>
        <div className="adm-filters">
          {segment<Metric>("Charts show", [["plays", "Plays"], ["time", "Time"]], metric, setMetric)}
          {segment("Date range", RANGES, days, setDays)}
        </div>
      </div>
      <PersonStats personId={personId} days={days} metric={metric} scope="household" />
    </>
  );
}
