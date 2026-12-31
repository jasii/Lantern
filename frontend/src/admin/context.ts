import { createContext, useContext } from "react";

interface AdminActions {
  onError: (message: string) => void;
  openCard: (slug: string) => void;
  openPerson: (id: string) => void;
  /** Opens Accounts at a family of this person. Left out where there is no Accounts tab; names are then plain text. */
  openFamily?: (name: string, personId: string) => void;
}

export const AdminContext = createContext<AdminActions>(null!);
export const useAdmin = () => useContext(AdminContext);
