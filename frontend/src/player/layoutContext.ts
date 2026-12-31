import { createContext, useContext } from "react";
import { STANDARD_LAYOUT, type PlayerLayout } from "../lib/playerLayout";

/** The signed-in profile's player layout; Standard when no provider is above (or the server sent none). */
export const LayoutContext = createContext<PlayerLayout>(STANDARD_LAYOUT);

export const useLayout = () => useContext(LayoutContext);
