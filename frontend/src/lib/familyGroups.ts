import type { HouseholdRef } from "./types";

interface Member {
  role: string;
  households?: HouseholdRef[];
}

/** The accounts of one family; `family` is null for the accounts that are in none. */
export interface FamilyGroup<F, A> {
  family: F | null;
  accounts: A[];
}

/**
 * Every family in the server's order with its accounts in the order given, then the accounts in no family, if any.
 * An adult in several families is listed in each of them.
 */
export function groupByFamily<F extends { id: string }, A extends Member>(families: F[], accounts: A[]): FamilyGroup<F, A>[] {
  const known = new Set(families.map((f) => f.id));
  const groups: FamilyGroup<F, A>[] = families.map((family) => ({
    family,
    accounts: accounts.filter((a) => a.households?.some((h) => h.id === family.id)),
  }));
  const rest = accounts.filter((a) => !a.households?.some((h) => known.has(h.id)));
  return rest.length ? [...groups, { family: null, accounts: rest }] : groups;
}

/** The family with this name that the person is in. Two families may share a name, so the person decides between them. */
export function familyOf<F extends { id: string; name: string }>(families: F[], accounts: (Member & { id: string })[], name: string, personId: string): F | undefined {
  const named = families.filter((f) => f.name === name);
  const person = accounts.find((a) => a.id === personId);
  return named.find((f) => person?.households?.some((h) => h.id === f.id)) ?? named[0];
}

const FAMILY_ROLES: Record<string, string> = { owner: "Owner", parent: "Parent", kid: "Child" };
const ACCOUNT_ROLES: Record<string, string> = { admin: "Admin", kid: "Child" };

/** What an account is in a family, after "Admin" when it also runs the server. */
export function roleInFamily(account: Member, familyId?: string): string {
  const own = ACCOUNT_ROLES[account.role] ?? "Parent";
  const inFamily = FAMILY_ROLES[account.households?.find((h) => h.id === familyId)?.role ?? ""];
  if (!inFamily) return own;
  return account.role === "admin" ? `${own} · ${inFamily}` : inFamily;
}
