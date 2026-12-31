export const PASSWORD_MIN = 8;

/** The rule in one line, shown at every field where a password is chosen. The server checks it too (backend/passwords.py). */
export const PASSWORD_HINT = `At least ${PASSWORD_MIN} characters, with a capital letter, a lower-case letter and a special character such as ! or ?. Not a common password, and without the name used to sign in.`;

const words = (text: string): string[] => text.toLowerCase().match(/[\p{L}\p{M}\p{N}]+/gu) ?? [];

/**
 * What is wrong with a password someone chooses, or "" when it can be sent. `name` is what the person signs in as.
 * Common passwords are refused by the server only.
 */
export function chosenPasswordProblem(password: string, name: string, what = "The password"): string {
  const missing = [
    password.length < PASSWORD_MIN && `at least ${PASSWORD_MIN} characters`,
    !/\p{Lu}/u.test(password) && "a capital letter",
    !/\p{Ll}/u.test(password) && "a lower-case letter",
    !/[^\p{L}\p{M}\p{N}\s]/u.test(password) && "a special character such as ! or ?",
  ].filter((m): m is string => !!m);
  if (missing.length) {
    const last = missing.pop();
    return `${what} needs ${missing.length ? `${missing.join(", ")} and ` : ""}${last}.`;
  }
  const parts = words(name);
  const folded = words(password).join("");
  if ([...parts, parts.join("")].some((p) => p.length >= 3 && folded.includes(p))) return `${what} can't contain the name used to sign in.`;
  return "";
}

/** What is wrong with a changed password before it is sent, or "" when it can go. */
export function passwordProblem(current: string, next: string, repeat: string, name: string): string {
  if (!current) return "Enter your current password.";
  const problem = chosenPasswordProblem(next, name, "The new password");
  if (problem) return problem;
  if (next === current) return "The new password must be different from the current one.";
  if (next !== repeat) return "The two new passwords don't match.";
  return "";
}
