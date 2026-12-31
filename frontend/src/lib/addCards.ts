/** Who may add cards to the main library, and which Cards pages they get. */
import { CARDS_PAGES, type CardsPage } from "../app/route";
import { isHouseholdAdult, isServerAdmin } from "./households";
import type { User } from "./types";

export type AddCards = "off" | "ask" | "auto";

/** The server admin always adds directly; a parent has their family's setting; an older server leaves it out, which means off. */
export function addCardsMode(user: Pick<User, "role" | "serverAdmin" | "household" | "addCards">): AddCards {
  if (user.role === "kid") return "off";
  if (isServerAdmin(user)) return "auto";
  return isHouseholdAdult(user) ? (user.addCards ?? "off") : "off";
}

/** The ways to add a card that a parent gets; everything else is the server admin's. */
const PARENT_PAGES: readonly CardsPage[] = ["", "create", "original"];

export const cardsPagesFor = (serverAdmin: boolean): readonly CardsPage[] => (serverAdmin ? CARDS_PAGES : PARENT_PAGES);

/** The page to show for an address: the start screen when the person doesn't have that one. */
export const cardsPageFor = (page: CardsPage, serverAdmin: boolean): CardsPage => (cardsPagesFor(serverAdmin).includes(page) ? page : "");

/** The labels and one-line explanations of the setting for each family. */
export const ADD_CARDS_CHOICES: { value: AddCards; label: string; hint: string }[] = [
  { value: "off", label: "Off", hint: "Parents in this family can't add cards." },
  { value: "ask", label: "Needs approval", hint: "Parents can add cards. You listen and approve each one first." },
  { value: "auto", label: "Automatic", hint: "Parents can add cards, and they go straight into the library." },
];

export const APPROVAL_NOTE = "The Lantern admin approves new cards first. You can follow yours under Cards you sent.";
