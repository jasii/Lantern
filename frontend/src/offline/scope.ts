import type { User } from "../lib/types";

/**
 * What one person's cached data belongs to: the account and the household they are in. An adult who belongs to
 * two households sees different books in each, so the library copy, covers and saved books are kept apart.
 */
export const scopeOf = (user: Pick<User, "id" | "household">): string => `${user.id}:${user.household?.id ?? "none"}`;
