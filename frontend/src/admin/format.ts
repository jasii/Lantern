export function duration(sec: number) {
  const mins = Math.round((sec || 0) / 60);
  if (mins < 1) return sec > 0 ? "<1m" : "0m";
  const h = Math.floor(mins / 60);
  return h ? `${h}h ${mins % 60}m` : `${mins}m`;
}

export function longDuration(sec: number) {
  const mins = Math.round((sec || 0) / 60);
  const h = Math.floor(mins / 60);
  return h ? `${h.toLocaleString()} h ${mins % 60} m` : `${mins} m`;
}

export function bytes(n: number) {
  if (!n) return "0 MB";
  if (n >= 1024 ** 3) return `${(n / 1024 ** 3).toFixed(1)} GB`;
  return `${Math.max(0.1, n / 1024 ** 2).toFixed(1)} MB`;
}

export const count = (n: number, one: string, many = `${one}s`) => `${n.toLocaleString()} ${n === 1 ? one : many}`;

export function ago(ts?: number) {
  if (!ts) return "Never";
  const s = Date.now() / 1000 - ts;
  if (s < 60) return "Just now";
  if (s < 3600) return `${Math.floor(s / 60)}m ago`;
  if (s < 86400) return `${Math.floor(s / 3600)}h ago`;
  if (s < 86400 * 30) return `${Math.floor(s / 86400)}d ago`;
  return day(ts);
}

export const day = (ts: number) =>
  new Date(ts * 1000).toLocaleDateString(undefined, { month: "short", day: "numeric", year: "numeric" });
export const when = (ts: number) =>
  new Date(ts * 1000).toLocaleString(undefined, { month: "short", day: "numeric", hour: "numeric", minute: "2-digit" });
export const localDay = (iso: string) => new Date(`${iso}T00:00:00`);
export const shortDay = (iso: string) => localDay(iso).toLocaleDateString(undefined, { month: "short", day: "numeric" });
export const hourName = (h: number) => `${h % 12 || 12} ${h < 12 ? "AM" : "PM"}`;
export const roleName = (role: string) => (role === "kid" ? "Child" : role === "admin" ? "Admin" : "Parent");
export const capital = (s: string) => s.charAt(0).toUpperCase() + s.slice(1);
