/** Audiobookshelf apps sign in with the child's and the family's name, so a new name has to be entered there too. */
export function RenameWarning({ of }: { of: "child" | "family" }) {
  return (
    <p className="rename-warning" role="alert">
      If any Audiobookshelf apps are connected, they will need to be set up again with the new {of === "family" ? "family name" : "name"}.
    </p>
  );
}

/** Whether a typed name needs new sign-ins. Capital letters and spaces around it don't count when signing in. */
export function isNewName(saved: string, typed: string): boolean {
  const next = typed.trim().toLowerCase();
  return !!next && next !== saved.trim().toLowerCase();
}
