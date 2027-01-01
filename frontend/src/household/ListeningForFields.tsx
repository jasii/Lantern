import { Avatar } from "../components/Avatar";
import { Loading } from "../components/Loading";
import type { ListeningFor, User } from "../lib/types";
import type { Member } from "./types";

interface Props {
  user: User;
  /** The family's children, or null until they have loaded. */
  kids: Member[] | null;
  value: ListeningFor;
  onChange: (next: ListeningFor) => void;
}

/** Any adult: whose history and statistics their own plays are saved to, for playing something for a child on the adult's account. */
export function ListeningForFields({ user, kids, value, onChange }: Props) {
  const toggle = (id: string, on: boolean) => {
    if (id === user.id) return onChange({ ...value, me: on });
    const others = value.children.filter((k) => k !== id);
    onChange({ ...value, children: on ? [...others, id] : others });
  };
  const people = [
    { id: user.id, name: `${user.username} (you)`, look: user, on: value.me },
    ...(kids ?? []).map((k) => ({ id: k.id, name: k.username, look: k, on: value.children.includes(k.id) })),
  ];

  return (
    <fieldset className="adm-rules">
      <legend>Count my listening for</legend>
      {!kids ? (
        <Loading />
      ) : (
        <>
          <span id="listening-for-hint" className="summary-hint">
            When you play something on your account, it is added to the history and statistics of everyone ticked here. Handy when you play for a child, in the car for example.
          </span>
          <div role="group" aria-label="Count my listening for" aria-describedby="listening-for-hint">
            {people.map((p) => (
              <label key={p.id} className="adm-check">
                <input type="checkbox" checked={p.on} onChange={(e) => toggle(p.id, e.target.checked)} />
                <Avatar who={p.look} size="xs" />
                <span>{p.name}</span>
              </label>
            ))}
          </div>
          {value.children.length > 0 && (
            <>
              <label className="adm-check">
                <input type="checkbox" aria-describedby="daily-time-hint" checked={!!value.usesDailyTime} onChange={(e) => onChange({ ...value, usesDailyTime: e.target.checked })} />
                <span>Use up their daily listening time</span>
              </label>
              <span id="daily-time-hint" className="summary-hint">When off, what you play for a child doesn't shorten the time they have left today.</span>
            </>
          )}
          <span className="summary-hint">Your place in each book stays on your account.</span>
        </>
      )}
    </fieldset>
  );
}
