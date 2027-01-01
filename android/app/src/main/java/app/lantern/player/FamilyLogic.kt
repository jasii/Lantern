package app.lantern.player

/** One tile on the "Who's listening?" screen: a member of the device's household. */
data class Profile(
    val id: String,
    val username: String,
    /** owner, parent or kid. */
    val role: String = "kid",
    val avatar: String? = null,
    val color: String? = null,
    /** Full address of the profile photo, or null (also for older servers). */
    val avatarUrl: String? = null,
    val hasPin: Boolean = false,
)

/** A household an adult belongs to (`/api/auth/login`, `/api/auth/me`). */
data class HouseholdInfo(val id: String, val name: String, val role: String)

// Same fallbacks and hash as frontend/src/lib/family.ts, so a profile keeps one colour on every device.
private val FALLBACK_COLORS = listOf("#e8590c", "#1971c2", "#2f9e44", "#c2255c", "#7048e8", "#0c8599", "#d9480f", "#a61e4d")
private val HEX = Regex("^#[0-9a-fA-F]{6}$")

/** The circle's colour as a hex string: the parent's choice, or a steady one per name. */
fun profileColorHex(profile: Profile): String {
    profile.color?.let { if (HEX.matches(it)) return it }
    var h = 7L
    profile.username.lowercase().codePoints().forEach { h = (h * 31 + it) and 0xFFFFFFFFL }
    return FALLBACK_COLORS[(h % FALLBACK_COLORS.size).toInt()]
}

/** ARGB int for [profileColorHex]. */
fun profileColorArgb(profile: Profile): Int = (0xFF000000L or profileColorHex(profile).substring(1).toLong(16)).toInt()

/** The most emoji (or letters) a profile circle has room for. */
const val GLYPHS_MAX = 3

/** The symbols of a text as a person counts them: a family, a flag or a thumb with a skin tone is one. The server counts the same way. */
fun symbolsOf(text: String): List<String> {
    val out = mutableListOf<String>()
    var flags = 0 // flag letters in a row: two make one flag
    for (cp in text.codePoints().toArray()) {
        val flag = cp in 0x1F1E6..0x1F1FF
        val type = Character.getType(cp)
        val joins = out.isNotEmpty() && (
            cp == 0x200D || out.last().endsWith('\u200D') ||
                type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt() ||
                cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F || (flag && flags % 2 == 1)
            )
        flags = if (flag) flags + 1 else 0
        val symbol = String(Character.toChars(cp))
        if (joins) out[out.lastIndex] += symbol else out += symbol
    }
    return out
}

/** What was typed as a picture, without spaces and cut to what fits. */
fun cleanGlyphs(text: String): String = symbolsOf(text.filterNot(Char::isWhitespace)).take(GLYPHS_MAX).joinToString("")

/** How big the symbols in a circle are drawn, as a share of its width: two or three fit side by side. */
fun glyphShare(glyph: String): Float = when (symbolsOf(glyph).size) {
    0, 1 -> 0.46f
    2 -> 0.34f
    else -> 0.25f
}

/** What sits in the circle: up to three emoji or letters, or the first letter of the name. */
fun profileGlyph(profile: Profile): String {
    profile.avatar?.let(::cleanGlyphs)?.takeIf { it.isNotEmpty() }?.let { return it }
    val name = profile.username.trim()
    if (name.isEmpty()) return "?"
    return String(Character.toChars(name.codePointAt(0))).uppercase()
}

/** Owner, Parent or Child (web `roleLabel`). */
fun roleLabel(role: String?): String = when (role) {
    "owner" -> "Owner"
    "parent" -> "Parent"
    else -> "Child"
}

/** Adults first, then children; each group by name. The server sends this order already, but the picker must not depend on it. */
fun orderProfiles(profiles: List<Profile>): List<Profile> =
    profiles.sortedWith(compareBy<Profile>({ if (it.role == "kid") 1 else 0 }, { it.username.lowercase() }))

/** "Try again in 3 min" from a Retry-After header (seconds); rounds up so it is never too short. */
fun retryAfterText(header: String?): String {
    val seconds = header?.trim()?.toDoubleOrNull()
    if (seconds == null || seconds.isNaN() || seconds <= 0) return "Try again in a little while"
    return "Try again in ${maxOf(1, Math.ceil(seconds / 60).toInt())} min"
}

/**
 * What a refused password sign-in says: the server's own sentence when it wrote one (a 429 carries how long to wait),
 * else a plain line. A 429 without words still says when to try again.
 */
fun loginFailureText(status: Int, detail: String?, retryAfter: String?): String = when {
    !detail.isNullOrBlank() -> detail
    status == 429 -> "Too many sign-in tries. ${retryAfterText(retryAfter)}"
    else -> "Login failed ($status)"
}

/** The `code` and `message` of an error body: `{"detail":"text"}` or `{"detail":{"code":"x","message":"text"}}`. */
data class ErrorDetail(val code: String?, val message: String?)

private val DETAIL_STRING = Regex("\"detail\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
private val DETAIL_OBJECT = Regex("\"detail\"\\s*:\\s*\\{([^{}]*)\\}")

private fun jsonStringField(source: String, name: String): String? =
    Regex("\"$name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(source)?.groupValues?.get(1)?.let(::unescapeJson)

private fun unescapeJson(text: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c != '\\' || i + 1 >= text.length) { out.append(c); i++; continue }
        when (val n = text[i + 1]) {
            'n' -> out.append('\n')
            't' -> out.append('\t')
            'u' -> {
                val hex = text.substring(i + 2, minOf(i + 6, text.length))
                val code = hex.toIntOrNull(16)
                if (hex.length == 4 && code != null) { out.append(code.toChar()); i += 6; continue }
                out.append('u')
            }
            else -> out.append(n)
        }
        i += 2
    }
    return out.toString()
}

/** Reads the error text and code out of a response body, whether `detail` is a sentence or an object. Never throws. */
fun parseErrorDetail(body: String?): ErrorDetail {
    if (body.isNullOrBlank()) return ErrorDetail(null, null)
    DETAIL_OBJECT.find(body)?.let { m ->
        val inner = m.groupValues[1]
        return ErrorDetail(jsonStringField(inner, "code"), jsonStringField(inner, "message")?.takeIf { it.isNotBlank() })
    }
    val text = DETAIL_STRING.find(body)?.groupValues?.get(1)?.let(::unescapeJson)?.takeIf { it.isNotBlank() }
    return ErrorDetail(null, text)
}

/** Sign-in said two accounts share this name: the person must type their family name too. */
class FamilyNameNeeded(message: String) : Exception(message)

const val FAMILY_NEEDED_TEXT = "Enter your family name too."

/** The failure to raise for a refused password sign-in: [FamilyNameNeeded] for `family_required`, else the usual sentence. */
fun loginFailure(status: Int, body: String?, retryAfter: String?): Exception {
    val d = parseErrorDetail(body)
    if (status == 409 && d.code == "family_required") return FamilyNameNeeded(d.message ?: FAMILY_NEEDED_TEXT)
    return IllegalStateException(loginFailureText(status, d.message, retryAfter))
}

/** What to tell the person after a refused PIN or switch (web `pinFailureText`). */
fun pinFailureText(status: Int, detail: String?, retryAfter: String?): String = when {
    status == 429 -> "Too many tries. ${retryAfterText(retryAfter)}"
    !detail.isNullOrBlank() -> detail
    status == 403 -> "Incorrect PIN"
    else -> "Couldn't do that. Try again."
}

/**
 * The profile to open on its own at launch: the saved one, when it is still in the household and
 * nobody just chose "Switch profile". Null shows the plain picker.
 */
fun autoProfileFor(autoId: String?, profiles: List<Profile>, suppressed: Boolean): Profile? {
    if (suppressed || autoId == null) return null
    return profiles.firstOrNull { it.id == autoId }
}

/** True when the saved auto profile is no longer in the household and should be forgotten. */
fun autoProfileGone(autoId: String?, profiles: List<Profile>): Boolean =
    autoId != null && profiles.none { it.id == autoId }

/** The PIN pad takes 4 to 8 digits, like the server. */
const val PIN_MIN_DIGITS = 4
const val PIN_MAX_DIGITS = 8

/** Digits after a key press: ignores anything but a digit and stops at [PIN_MAX_DIGITS]. */
fun pinAfterKey(pin: String, key: Char): String =
    if (key in '0'..'9' && pin.length < PIN_MAX_DIGITS) pin + key else pin

/** Any adult (owner, parent, server admin) manages the household's children; kids and signed-out never do. */
fun canManageFamily(role: String?): Boolean = !role.isNullOrEmpty() && role != "kid"

const val NO_FAMILY_MESSAGE = "You're not in a family yet. Ask a parent in the family to send you an invite."

/**
 * An adult who is in no household and is not the server admin sees no cards (the server answers with none): the
 * library says why. Unknown until [me] has loaded, so nothing flashes meanwhile.
 */
fun hasNoFamily(me: MeInfo?, role: String?, serverAdmin: Boolean): Boolean =
    me != null && canManageFamily(role) && !serverAdmin && !me.serverAdmin &&
        me.households.isEmpty() && me.activeHouseholdId == null && me.householdRole == null

/** "Name (Role)" line of the household chooser. */
fun householdLine(h: HouseholdInfo): String = "${h.name} · ${roleLabel(h.role)}"

/** The role line under the name in the account menu: Owner, Parent or Child in the household; "Admin" when no household is known. */
fun accountLabel(role: String?, householdRole: String?, serverAdmin: Boolean): String = when {
    householdRole != null -> roleLabel(householdRole)
    serverAdmin -> "Admin"
    role == "kid" -> "Child"
    else -> "Parent"
}

/**
 * Who counts as signed in. A session (a token) always does. A child chosen at the picker with no connection has none
 * yet ([offlinePerson] is their id): they count too, so the library, the widget and the car work from what is
 * saved on the device. A token the person never had, or a different [offlinePerson], never makes [userId] signed in.
 */
fun signedInId(hasToken: Boolean, userId: String?, offlinePerson: String?): String? =
    if (userId != null && (hasToken || offlinePerson == userId)) userId else null

/**
 * What the device remembers of the household between launches, for the picker when the server cannot be reached:
 * the last profile list and, per child, the last known account (so the volume cap and player layout still hold).
 * Never holds a token.
 */
data class FamilyCache(
    val profiles: List<Profile> = emptyList(),
    val users: Map<String, LanternUser> = emptyMap(),
)

/** A fresh profile list replaces the old one; a child who is no longer in it is forgotten. */
fun FamilyCache.withProfiles(list: List<Profile>): FamilyCache {
    val ids = list.map { it.id }.toSet()
    return FamilyCache(list, users.filterKeys { it in ids })
}

/** Remembers a child's account; anybody else is never kept. */
fun FamilyCache.withUser(user: LanternUser): FamilyCache =
    if (user.role == "kid") copy(users = users + (user.id to user)) else this

/** True when a book is saved in full and the rules to follow offline are stored: without them a child's limits are unknown. */
fun savedBooksUsable(downloadedBooks: Int, manifestParsable: Boolean): Boolean = downloadedBooks > 0 && manifestParsable

/**
 * Whether a profile on the picker may be opened with no connection. Only a child without a PIN, whose account and
 * saved books (with the stored rules) are on this device: the server itself refuses everybody else without a PIN.
 */
fun offlineEligible(profile: Profile?, cachedUser: LanternUser?, hasUsableBooks: Boolean): Boolean =
    profile != null && profile.role == "kid" && !profile.hasPin && cachedUser != null && cachedUser.id == profile.id && hasUsableBooks

const val OFFLINE_PICKER_LINE = "No connection. Children without a PIN can open their saved books."
const val OFFLINE_NOBODY_LINE = "No connection. Try again when you're back online."

/** The line above the cached profiles while the server cannot be reached. */
fun offlinePickerLine(anyEligible: Boolean): String = if (anyEligible) OFFLINE_PICKER_LINE else OFFLINE_NOBODY_LINE

/** What a tap on a cached profile says when it cannot be opened; null when it can. */
fun offlineTapMessage(profile: Profile, eligible: Boolean): String? = when {
    eligible -> null
    profile.role != "kid" || profile.hasPin -> "${profile.username} needs a connection to sign in."
    else -> "${profile.username} has no saved books on this device."
}

/** Spoken state of a cached profile that cannot be opened now, or null when it can. */
fun offlineTileState(eligible: Boolean): String? = if (eligible) null else "Needs a connection"

/** Seconds between quiet tries for the server while the picker shows the cached profiles. */
const val PICKER_RETRY_SEC = 15L

/** Connect timeout for the profile list, so the picker does not hang away from home. */
const val PICKER_CONNECT_SEC = 5L

/** Whether the picker should fall back to the cache: the list failed on the network (not a refusal) and there is something to show. */
fun showsCachedProfiles(failure: Throwable?, cached: List<Profile>): Boolean = failure is java.io.IOException && cached.isNotEmpty()
