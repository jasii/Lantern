import type { ReactNode } from "react";

const PATHS = {
  files: "M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8zM14 3v5h5",
  stories: "M12 6c-2-2-5-2-8-1v13c3-1 6-1 8 1 2-2 5-2 8-1V5c-3-1-6-1-8 1zM12 6v13",
  podcast: "M9 5a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0zM5 11a7 7 0 0 0 14 0M12 18v3M9 21h6",
  youtube: "M4 6h16a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1zM10 9l5 3-5 3z",
  refresh: "M20 11a8 8 0 1 0-2 6M20 4v7h-7",
  shelf: "M5 4v16M10 4v16M14 5l5 15M3 20h18",
  card: "M7 3h10a1 1 0 0 1 1 1v16a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1zM9 17h6",
  print: "M7 9V3h10v6M7 18H4v-7h16v7h-3M7 14h10v7H7z",
  archive: "M4 8h16v12H4zM3 4h18v4H3zM10 12h4",
  trash: "M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13",
  details: "M4 6h16M4 12h16M4 18h10",
  picture: "M4 5h16v14H4zM4 16l5-5 4 4 2-2 5 5M15 9h.01",
  sound: "M5 9v6h4l5 4V5L9 9zM17 9a4 4 0 0 1 0 6",
  chevron: "M9 5l7 7-7 7",
} as const;

export function Icon({ name, className }: { name: keyof typeof PATHS; className?: string }) {
  return (
    <svg className={className} viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d={PATHS[name]} />
    </svg>
  );
}

/** The inside of a row in a bordered box: icon, title, one line of help, chevron. */
export function RowBody({ icon, title, hint }: { icon: keyof typeof PATHS; title: ReactNode; hint?: ReactNode }) {
  return (
    <>
      <Icon name={icon} className="cc-row-icon" />
      <span className="cc-row-text">
        <span className="cc-row-title">{title}</span>
        {hint && <span className="cc-hint">{hint}</span>}
      </span>
      <Icon name="chevron" className="cc-row-go" />
    </>
  );
}
