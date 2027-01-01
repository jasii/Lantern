package app.lantern.player

import java.net.URLDecoder

/** Plain helpers for accepting an invite inside the app. Wording matches the web `InvitePage`. */

/** An invite pasted by hand: the token, and the server address when a whole link was pasted. */
data class InviteRef(val token: String, val serverUrl: String?)

/** What `GET /api/invites/{token}` says. [status] is "valid", "used" or "expired". */
data class InviteLookup(val kind: String, val householdName: String?, val valid: Boolean, val status: String)

private val TOKEN_CHARS = Regex("[A-Za-z0-9_.~-]+")
private val LINK_PARTS = Regex("^(https?://[^/?#\\s]+)([^?#\\s]*)", RegexOption.IGNORE_CASE)

/**
 * Reads a pasted invite: a link such as `https://home.example/invite/<token>` (the address comes with it), a
 * `/invite/<token>` path, or the bare token. Returns null when nothing usable is there.
 */
fun parseInviteInput(input: String): InviteRef? {
    val text = input.trim()
    if (text.isEmpty() || text.any { it.isWhitespace() }) return null
    val link = LINK_PARTS.find(text)
    val path = if (link != null) link.groupValues[2] else text.substringBefore('?').substringBefore('#')
    val segments = path.split('/').filter { it.isNotEmpty() }
    val at = segments.indexOf("invite")
    val raw = when {
        at >= 0 -> segments.getOrNull(at + 1) ?: return null
        link == null && segments.size == 1 -> segments[0]
        else -> return null
    }
    val token = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: return null
    if (!TOKEN_CHARS.matches(token)) return null
    return InviteRef(token, link?.groupValues?.get(1))
}

/** Why the look at a link failed. */
fun inviteLookupFailure(status: Int, retryAfter: String?): String = when (status) {
    404 -> "This link is not valid. Ask for a new one."
    429 -> "Too many tries. ${retryAfterText(retryAfter)}"
    else -> "Couldn't open this link. Try again in a moment."
}

/** Why using a link failed. A server message wins; 410 means the link can't be used any more. */
fun inviteAcceptFailure(status: Int, detail: String?, retryAfter: String?, fallback: String = "Couldn't use this link. Try again."): String = when {
    status == 429 -> "Too many tries. ${retryAfterText(retryAfter)}"
    status == 410 -> detail?.takeIf { it.isNotBlank() } ?: "This link can't be used any more."
    !detail.isNullOrBlank() -> detail
    else -> fallback
}

/** The problem with a link that can't be used, or null when it can. */
fun inviteProblem(info: InviteLookup): String? = when {
    info.valid -> null
    info.status == "used" -> "This link has already been used. Ask for a new one."
    else -> "This link has expired. Ask for a new one."
}

fun inviteJoins(info: InviteLookup) = info.kind == "join_parent"

/** A link made by a server admin can already name the household. */
fun invitePresetName(info: InviteLookup) = !inviteJoins(info) && !info.householdName.isNullOrBlank()

/** The person names the household when the link doesn't. */
fun inviteAsksName(info: InviteLookup) = !inviteJoins(info) && !invitePresetName(info)

fun inviteHeading(info: InviteLookup): String = when {
    inviteJoins(info) -> "Join ${info.householdName ?: "a family"}"
    invitePresetName(info) -> "You're invited to run ${info.householdName}"
    else -> "Set up your family"
}

fun inviteIntro(info: InviteLookup): String = when {
    inviteJoins(info) -> "Make your account to join ${info.householdName ?: "this family"} as a parent."
    invitePresetName(info) -> "Make your account to run ${info.householdName}. You will be its owner."
    else -> "Make your account and name your family. You will be its owner."
}

fun inviteSubmitLabel(info: InviteLookup) = if (inviteJoins(info)) "Create account and join" else "Create account"

/** The first thing wrong with the form, or null. Same limits as the web form: name 2 to 40, PIN 4 to 8 numbers. */
fun inviteFormProblem(info: InviteLookup, username: String, password: String, pin: String, householdName: String): String? = when {
    inviteAsksName(info) && householdName.isBlank() -> "Enter a family name."
    username.trim().length < 2 -> "Your name needs at least 2 characters."
    chosenPasswordProblem(password, username) != null -> chosenPasswordProblem(password, username)
    pin.length !in 4..8 || !pin.all { it in '0'..'9' } -> "The PIN is 4 to 8 numbers."
    else -> null
}
