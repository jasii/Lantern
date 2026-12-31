import { createContext, useContext } from "react";

interface CardsActions {
  /** Opens a card in the library. Rejects with a message when the card is gone. */
  openCard: (slug: string) => Promise<void>;
  /** The library has a new card: ask for the list again. */
  libraryChanged: () => void;
}

export const CardsContext = createContext<CardsActions>(null!);
export const useCards = () => useContext(CardsContext);
