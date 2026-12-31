export function formatTime(sec: number): string {
  if (!Number.isFinite(sec) || sec < 0) return "0:00";
  const whole = Math.floor(sec);
  return `${Math.floor(whole / 60)}:${String(whole % 60).padStart(2, "0")}`;
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes)) return "";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export function formatLeft(sec: number): string {
  const mins = Math.floor(sec / 60);
  if (mins < 1) return "under 1 m left";
  const hours = Math.floor(mins / 60);
  return hours ? `${hours} h ${mins % 60} m left` : `${mins} m left`;
}

export const padTrack = (num: number) => String(num).padStart(2, "0");
