package app.lantern.player

/** Plain helpers for the families on the server admin's Accounts tab. Wording and rules match the web page (`AccountsTab`). */

/** A household as `GET /api/admin/households` lists it: names, owner and head counts only. */
data class AdminHousehold(
    val id: String,
    val name: String,
    /** Null when the household has no owner on record. */
    val ownerUsername: String?,
    val adults: Int,
    val children: Int,
    val createdAt: Double,
)

/** A household that waits for its owner to open a named link (`GET /api/admin/household-invites`). Never carries the token. */
data class WaitingHousehold(val id: String, val householdName: String, val createdAt: Double, val expiresAt: Double)

/** An account with the households it belongs to, from `GET /api/admin/users`. */
data class AdminAccount(val id: String, val username: String, val households: List<HouseholdInfo>)

/** The links that already name their household; unnamed "start a household" links are not listed as households. */
fun waitingOnly(invites: List<WaitingHousehold>): List<WaitingHousehold> = invites.filter { it.householdName.isNotBlank() }

/** The accounts that are a plain parent (not owner, not child) in [householdId]: who ownership can pass to. */
fun parentsOf(users: List<AdminAccount>, householdId: String): List<Profile> =
    users.filter { u -> u.households.any { it.id == householdId && it.role == "parent" } }
        .map { Profile(it.id, it.username, "parent") }

/** "None" when a household has no owner. */
fun ownerLabel(h: AdminHousehold): String = h.ownerUsername?.takeIf { it.isNotBlank() } ?: "None"

/** The accounts of one family; [family] is null for the accounts that are in none. */
data class FamilyGroup(val family: AdminHousehold?, val accounts: List<ServerAccount>)

/**
 * Every family in the server's order with its accounts in the order given, then the accounts in no family, if any.
 * An adult in several families is listed in each of them.
 */
fun groupByFamily(families: List<AdminHousehold>, accounts: List<ServerAccount>): List<FamilyGroup> {
    val known = families.map { it.id }.toSet()
    val groups = families.map { f -> FamilyGroup(f, accounts.filter { a -> a.households.any { it.id == f.id } }) }
    val rest = accounts.filter { a -> a.households.none { it.id in known } }
    return if (rest.isEmpty()) groups else groups + FamilyGroup(null, rest)
}

/** What an account is in a family ("Owner", "Parent", "Child"), after "Admin" when it also runs the server. */
fun roleInFamily(account: ServerAccount, familyId: String?): String {
    val inFamily = when (account.households.firstOrNull { it.id == familyId }?.role) {
        "owner" -> "Owner"
        "parent" -> "Parent"
        "kid" -> "Child"
        else -> return roleName(account.role)
    }
    return if (account.role == "admin") "${roleName(account.role)} · $inFamily" else inFamily
}

/** "2 adults · 1 child", and a word when nobody owns the family. */
fun familySummary(h: AdminHousehold): String = headCounts(h.adults, h.children) + if (h.ownerUsername.isNullOrBlank()) " · No owner" else ""

/** "2 adults · 1 child". */
fun headCounts(adults: Int, children: Int): String = "${countText(adults, "adult")} · ${countText(children, "child", "children")}"

/** The household name rule: 1 to 60 characters once trimmed. Null when fine. */
fun householdNameError(name: String): String? =
    if (name.trim().length in 1..60) null else "Family name must be 1 to 60 characters"

/** Why the "set up the owner now" fields can't be sent, else null. Same limits as the server. */
fun ownerNowError(name: String, username: String, password: String, pin: String): String? = when {
    householdNameError(name) != null -> householdNameError(name)
    username.trim().length !in 2..40 -> "Username must be 2 to 40 characters"
    chosenPasswordProblem(password, username) != null -> chosenPasswordProblem(password, username)
    !pinValid(pin.trim()) -> "PIN must be 4 to 8 digits"
    else -> null
}

/** The message sent along with a named owner link. */
fun ownerInviteMessage(householdName: String, url: String): String = "You're invited to run $householdName on Lantern: $url"

/** The confirm text for deleting a household, as the web page words it. */
fun deleteWarning(h: AdminHousehold): String =
    "This deletes ${h.name} and its ${countText(h.children, "child", "children")}, with their listening history. " +
        "The adults keep their accounts. It can't be undone."

/** Delete is enabled only once the household's exact name is typed. */
fun deleteConfirmed(typed: String, h: AdminHousehold): Boolean = typed == h.name
