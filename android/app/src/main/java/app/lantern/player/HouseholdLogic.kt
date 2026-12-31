package app.lantern.player

import java.net.URLEncoder

/** Plain helpers for the household view. Wording and rules match the web household view (`lib/households.ts`, `ChildrenTab`). */

/** A child's listening rules as `GET /api/household/children/{id}/rules` returns them. */
data class ChildRules(
    val pin: Boolean = false,
    val hasAppPassword: Boolean = false,
    val dailyLimitMinutes: Int? = null,
    val quietStart: String = "",
    val quietEnd: String = "",
    val requireApproval: Boolean = false,
    val storyLock: Boolean = false,
    val storyLockSlug: String? = null,
    val curated: Boolean = false,
    val avatar: String? = null,
    val color: String? = null,
    val avatarUrl: String? = null,
    /** Null when an older server sends no casting choice. */
    val castMode: String? = null,
    val castDevices: List<String> = emptyList(),
    /** "YYYY-MM-DD", or null when none is set. */
    val birthday: String? = null,
    val ageFilter: Boolean = false,
    /** False when an older server sends no birthday or age filter, which are then never saved. */
    val hasAgeRules: Boolean = false,
    /** Whether they get the yearly Lantern Recap; null when the server offers none. */
    val recap: Boolean? = null,
    /** Which books they may save on a device (see [OFFLINE_CHOICES]); null when an older server sends no choice. */
    val offline: String? = null,
    val offlineCards: List<String> = emptyList(),
)

const val OFFLINE_SHELF = "shelf"
const val OFFLINE_PICKED = "picked"
const val OFFLINE_ALL = "all"

private val OFFLINE_CHOICES = listOf("off" to "None", OFFLINE_SHELF to "Their shelf", OFFLINE_PICKED to "Only books I pick", OFFLINE_ALL to "Everything they can play")

/** The choices for "Books they can save on a device". Without a curated shelf there is no "Their shelf". */
fun offlineChoices(curated: Boolean): List<Pair<String, String>> = OFFLINE_CHOICES.filter { curated || it.first != OFFLINE_SHELF }

/** The choice shown as picked: without a curated shelf, "their shelf" is everything they can play. */
fun offlineShown(value: String, curated: Boolean): String = if (value == OFFLINE_SHELF && !curated) OFFLINE_ALL else value

/**
 * The name a child signs in with in an Audiobookshelf app. With the family it also works when a child in another family
 * has the same name. The server splits at the last "@", so a family with one in its name can't be added.
 */
fun appSignInName(name: String, family: String): String = if (family.isEmpty() || "@" in family) name else "$name@$family"

/** Whose profile photo a call changes, and where. */
sealed class PhotoTarget(val path: String) {
    /** The signed-in adult's own. */
    data object Me : PhotoTarget("/api/me/avatar-photo")
    /** A child of the family, or for the server admin a child of any family. */
    data class Child(val id: String) : PhotoTarget("/api/household/children/$id/avatar-photo")
    /** Any account (server admin). */
    data class Account(val id: String) : PhotoTarget("/api/admin/users/$id/avatar-photo")
}

/** Whose history and statistics an adult's own plays are added to. [children] are account ids. */
data class ListeningFor(val me: Boolean = true, val children: List<String> = emptyList(), val usesDailyTime: Boolean = false)

/** Ticks or unticks one person; [selfId] is the adult. */
fun ListeningFor.toggled(id: String, selfId: String, on: Boolean): ListeningFor = when {
    id == selfId -> copy(me = on)
    on -> copy(children = children - id + id)
    else -> copy(children = children - id)
}

/** Whether both say the same; the order people were ticked in doesn't count. */
fun ListeningFor.sameAs(other: ListeningFor): Boolean =
    me == other.me && usesDailyTime == other.usesDailyTime && children.toSet() == other.children.toSet()

/** What is wrong with the account page's form, or null. */
fun ownAccountError(name: String, hasPin: Boolean, currentPin: String, newPin: String, listening: ListeningFor?): String? = when {
    name.trim().length < 2 -> "A name needs at least 2 characters."
    currentPin.isNotEmpty() && newPin.isEmpty() -> "Enter the new PIN too, or clear the current one."
    newPin.isNotEmpty() && !pinValid(newPin) -> "A PIN is 4 to 8 numbers."
    newPin.isNotEmpty() && hasPin && currentPin.isEmpty() -> "Enter your current PIN too."
    listening != null && !listening.me && listening.children.isEmpty() -> "Pick at least one person to count your listening for."
    else -> null
}

/** The birthday and age filter a save sends. */
data class AgeRules(val birthday: String?, val ageFilter: Boolean)

/** The household and its people from `GET /api/household`. [members] is owner first, then parents, then children. */
data class HouseholdData(val id: String, val name: String, val ownerId: String, val role: String, val members: List<Profile>) {
    val adults: List<Profile> get() = members.filter { it.role != "kid" }
    val children: List<Profile> get() = members.filter { it.role == "kid" }
}

/** A waiting invite link. The server never lists the token, only the one that was just made returns it. */
data class InviteInfo(val id: String, val createdAt: Double, val expiresAt: Double)

/** The parts of the household view. The Family tab holds the name, the children and, for the owner, the adults. */
enum class FamilyTab(val label: String) {
    FAMILY("Family"),
    APPROVALS("Approvals"),
    LISTENING("Listening"),
    ACCOUNT("Account"),
    // The server admin's tabs. They sit in their own group (see [isAdminTab]) so the tab row stays short.
    ADMIN_OVERVIEW("Overview"),
    ADMIN_PEOPLE("People"),
    ADMIN_HISTORY("History"),
    ADMIN_ACCOUNTS("Accounts"),
    ADMIN_LIBRARY("Library"),
    ADMIN_COLLECTIONS("Collections"),
    ADMIN_SYSTEM("System"),
    SERVER("Server"),
}

/** Tabs only the server admin sees: statistics, accounts and library tabs, and the live Server tab. */
val FamilyTab.isAdminTab: Boolean
    get() = when (this) {
        FamilyTab.ADMIN_OVERVIEW, FamilyTab.ADMIN_PEOPLE, FamilyTab.ADMIN_HISTORY, FamilyTab.ADMIN_ACCOUNTS, FamilyTab.ADMIN_LIBRARY, FamilyTab.ADMIN_COLLECTIONS, FamilyTab.ADMIN_SYSTEM, FamilyTab.SERVER -> true
        else -> false
    }

/** The tabs of the household row: a household adult's own tabs. */
fun householdTabs(tabs: List<FamilyTab>): List<FamilyTab> = tabs.filter { !it.isAdminTab }

/** The tabs of the Admin group, for the second row. */
fun adminTabs(tabs: List<FamilyTab>): List<FamilyTab> = tabs.filter { it.isAdminTab }

/** The tabs for this person: a household [role] (owner, parent or null) and whether they are the server admin. */
fun familyTabs(role: String?, serverAdmin: Boolean): List<FamilyTab> = buildList {
    if (role == "owner" || role == "parent") {
        add(FamilyTab.FAMILY)
        add(FamilyTab.APPROVALS)
        add(FamilyTab.LISTENING)
        add(FamilyTab.ACCOUNT)
    }
    // Statistics, accounts, the library and live streams show every household, so only the server admin gets them.
    if (serverAdmin) {
        add(FamilyTab.ADMIN_OVERVIEW)
        add(FamilyTab.ADMIN_PEOPLE)
        add(FamilyTab.ADMIN_HISTORY)
        add(FamilyTab.ADMIN_ACCOUNTS)
        add(FamilyTab.ADMIN_LIBRARY)
        add(FamilyTab.ADMIN_COLLECTIONS)
        add(FamilyTab.ADMIN_SYSTEM)
        add(FamilyTab.SERVER)
    }
}

/** The daily limit in minutes as the hours and minutes text the editor shows. Empty means no limit. */
fun splitLimit(minutes: Int?): Pair<String, String> =
    if (minutes == null || minutes <= 0) "" to "" else (minutes / 60).toString() to (minutes % 60).toString()

/** Hours and minutes text back to total minutes; null for no limit. Blank or bad text counts as 0. */
fun joinLimit(hours: String, minutes: String): Int? {
    val h = hours.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
    val m = minutes.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
    val total = h * 60 + m
    return if (total > 0) total else null
}

/** The server accepts 1 to 1440 minutes a day. */
const val MAX_LIMIT_MINUTES = 1440

/** "2 h 30 min a day", "45 min a day", "1 h a day", or "No daily limit". */
fun limitText(minutes: Int?): String {
    if (minutes == null || minutes <= 0) return "No daily limit"
    val h = minutes / 60
    val m = minutes % 60
    return listOfNotNull(if (h > 0) "$h h" else null, if (m > 0) "$m min" else null).joinToString(" ") + " a day"
}

/** One line of chips from a child's saved rules. [bookTitle] names the locked book when it is known. */
fun ruleChips(rules: ChildRules, bookTitle: String?): List<String> = buildList {
    add(if (rules.pin) "PIN on" else "No PIN")
    add(limitText(rules.dailyLimitMinutes))
    if (rules.quietStart.isNotEmpty() && rules.quietEnd.isNotEmpty()) add("Quiet ${rules.quietStart} to ${rules.quietEnd}")
    if (rules.storyLock) add("Locked to ${bookTitle ?: "one book"}")
    if (rules.curated) add("Curated shelf")
    if (rules.requireApproval) add("New books need approval")
    if (rules.ageFilter) add("Books for their age")
}

/** A copy of the list with the item at [from] moved to [to] (clamped); an equal list when nothing moves. */
fun <T> moveItem(list: List<T>, from: Int, to: Int): List<T> {
    if (from !in list.indices) return list.toList()
    val target = to.coerceIn(0, list.size - 1)
    if (target == from) return list.toList()
    val next = list.toMutableList()
    next.add(target, next.removeAt(from))
    return next
}

/** Adds a slug at the end unless it is already there. */
fun addToList(list: List<String>, slug: String): List<String> = if (slug in list) list.toList() else list + slug

fun removeFromList(list: List<String>, slug: String): List<String> = list.filter { it != slug }

/** The link an owner shares for an invite [token]: `<server>/invite/<token>`. */
fun inviteUrl(serverUrl: String, token: String): String =
    serverUrl.trimEnd('/') + "/invite/" + URLEncoder.encode(token, "UTF-8").replace("+", "%20")

/** "Expires in 3 days" / "Expires today" for a pending invite, from epoch seconds. */
fun expiresText(expiresAt: Double, nowMs: Long = System.currentTimeMillis()): String {
    val days = Math.ceil((expiresAt * 1000 - nowMs) / 86_400_000.0).toInt()
    return when {
        days <= 0 -> "Expires today"
        days == 1 -> "Expires in 1 day"
        else -> "Expires in $days days"
    }
}

/** What to do with a child's PIN on save: leave it, remove it, or set a new one. */
sealed class PinChange {
    object Keep : PinChange()
    object Remove : PinChange()
    data class Set(val pin: String) : PinChange()
}

/**
 * The PIN change for the editor's switch and field, or null when the switch is on for a child with no PIN and nothing is typed
 * (the caller shows "Enter a PIN, or turn the PIN off.").
 */
fun pinChange(pinOn: Boolean, hadPin: Boolean, typed: String): PinChange? {
    val pin = typed.trim()
    return when {
        !pinOn -> if (hadPin) PinChange.Remove else PinChange.Keep
        pin.isNotEmpty() -> PinChange.Set(pin)
        hadPin -> PinChange.Keep
        else -> null
    }
}

/** Whether a PIN is 4 to 8 digits, as the server asks. */
fun pinValid(pin: String): Boolean = pin.length in 4..8 && pin.all { it in '0'..'9' }

/** Whether a typed name needs new sign-ins in Audiobookshelf apps. Capital letters and spaces around it don't count when signing in. */
fun isNewName(saved: String, typed: String): Boolean = typed.isNotBlank() && !typed.trim().equals(saved.trim(), ignoreCase = true)

const val RENAME_CHILD_WARNING = "If any Audiobookshelf apps are connected, they will need to be set up again with the new name."
const val RENAME_FAMILY_WARNING = "If any Audiobookshelf apps are connected, they will need to be set up again with the new family name."

/** A message when the editor's fields can't be saved, else null. */
fun childFormError(name: String, hours: String, minutes: String, quietStart: String, quietEnd: String, pinProblem: Boolean): String? {
    val total = joinLimit(hours, minutes)
    return when {
        name.trim().length < 2 -> "A name needs at least 2 letters."
        total != null && total > MAX_LIMIT_MINUTES -> "A daily limit can be at most 24 hours."
        normalizeClock(quietStart) == null || normalizeClock(quietEnd) == null -> "Quiet hours must look like 19:30."
        !quietPairValid(normalizeClock(quietStart)!!, normalizeClock(quietEnd)!!) -> "Set both a start and an end for quiet hours, or neither."
        pinProblem -> "Enter a PIN, or turn the PIN off."
        else -> null
    }
}
