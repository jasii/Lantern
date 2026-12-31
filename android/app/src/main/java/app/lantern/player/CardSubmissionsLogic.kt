package app.lantern.player

import java.util.Locale

/*
 * Parents adding cards to the library: who may, the cards waiting for the server admin, and unfinished drafts.
 * No Android types, so it can be tested. The words follow the web app.
 */

/** A family's setting, as the server writes it. */
const val ADD_CARDS_OFF = "off"
const val ADD_CARDS_ASK = "ask"
const val ADD_CARDS_AUTO = "auto"

/** The server's `addCards`: null when it sent none (an older server); anything unknown counts as off. */
fun parseAddCards(value: Any?): String? = when (value) {
    null -> null
    ADD_CARDS_ASK -> ADD_CARDS_ASK
    ADD_CARDS_AUTO -> ADD_CARDS_AUTO
    else -> ADD_CARDS_OFF
}

/**
 * Who gets the Cards page and "Add to library". [parent] is an unlocked adult: never a child, never a locked phone.
 * With no setting from the server, only the server admin may add.
 */
fun mayAddCards(serverAdmin: Boolean, parent: Boolean, addCards: String?): Boolean =
    parent && (serverAdmin || addCards == ADD_CARDS_ASK || addCards == ADD_CARDS_AUTO)

/** The server admin's own cards always go straight in. */
fun needsApproval(serverAdmin: Boolean, addCards: String?): Boolean = !serverAdmin && addCards == ADD_CARDS_ASK

const val ADD_CARDS_ASK_NOTE = "The Lantern admin approves new cards before they go in the library."
const val ADD_CARDS_OFF_NOTICE = "Adding cards is turned off for your family."
const val ORIGINAL_CARD_HOW = "To add an original card, hold it to the back of your phone and choose Add to library."
const val SENT_FOR_APPROVAL = "Sent for approval"
const val SENT_FOR_APPROVAL_NOTE = "The Lantern admin checks it first. You can follow it under Cards you sent."
const val CARD_ALREADY_WAITING = "This card is already waiting for the Lantern admin to approve it."

/** The server admin's choice for one family. */
class AddCardsChoice(val wire: String, val label: String, val help: String)

val ADD_CARDS_CHOICES = listOf(
    AddCardsChoice(ADD_CARDS_OFF, "Off", "Parents in this family can't add cards."),
    AddCardsChoice(ADD_CARDS_ASK, "Needs approval", "You check each card before it goes in the library."),
    AddCardsChoice(ADD_CARDS_AUTO, "Automatic", "Cards parents add go straight into the library."),
)

/** A track of a waiting card. [n] is what the audio route takes. */
data class ReviewTrack(val n: Int, val title: String, val seconds: Double)

/** A card a parent sent. [household], [sender], [trackList] and [coverPath] come only with the server admin's list. */
data class CardSubmission(
    val id: String,
    /** "original", "create" or "share" (the book is in the library and the family asks to have it). */
    val kind: String,
    val title: String,
    val author: String,
    val tracks: Int,
    val seconds: Double,
    /** "waiting", "approved" or "declined". */
    val status: String,
    val reason: String = "",
    val slug: String? = null,
    val household: String = "",
    val sender: String = "",
    val trackList: List<ReviewTrack> = emptyList(),
    val coverPath: String? = null,
)

fun isShareRequest(s: CardSubmission): Boolean = s.kind == "share"

/** A request to share a book is sent without its title until it is approved. */
fun submissionTitle(s: CardSubmission): String = s.title.ifBlank { "Original card" }

fun submissionStatusText(status: String): String = when (status) {
    "waiting" -> "Waiting for approval"
    "approved" -> "Added"
    "declined" -> "Not added"
    else -> ""
}

/** The server admin's reason, under a declined card; "" when there is none. */
fun declineReasonLine(s: CardSubmission): String =
    if (s.status == "declined" && s.reason.isNotBlank()) "Reason: ${s.reason.trim()}" else ""

/** "12 tracks · 45 min", leaving out what isn't known. */
fun cardLengthLine(tracks: Int, seconds: Double): String =
    listOf(if (tracks > 0) trackCountText(tracks) else "", if (seconds > 0) trackTimeText(seconds) else "")
        .filter { it.isNotEmpty() }.joinToString(" · ")

/** "Sent by Ann · The Smiths". */
fun senderLine(s: CardSubmission): String {
    val who = listOf(s.sender, s.household).filter { it.isNotBlank() }.joinToString(" · ")
    return if (who.isEmpty()) "" else "Sent by $who"
}

const val SHARE_REQUEST_NOTE = "This book is already in the library. The family asks to have it."

const val DECLINE_REASON_MAX = 300

fun declineReason(text: String): String = text.trim().take(DECLINE_REASON_MAX)

/** "0:05", "12:30", "1:02:03". */
fun playerClock(ms: Long): String {
    val total = maxOf(0L, ms) / 1000
    val h = total / 3600
    val m = total % 3600 / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

fun waitingTitle(count: Int): String = if (count > 0) "Cards waiting for you ($count)" else "Cards waiting for you"

/** The number on a badge, or null for no badge. */
fun waitingBadge(count: Int): String? = when {
    count <= 0 -> null
    count > 99 -> "99+"
    else -> count.toString()
}

/** An unfinished "Create a card", from the server's list. */
data class DraftSummary(val draftId: String, val title: String, val tracks: Int, val seconds: Double)

fun draftTitle(d: DraftSummary): String = d.title.ifBlank { "Untitled card" }

/** "12 tracks, 41 min", under an unfinished card. */
fun draftLine(d: DraftSummary): String =
    listOf(if (d.tracks > 0) trackCountText(d.tracks) else "", if (d.seconds > 0) trackTimeText(d.seconds) else "")
        .filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { "No audio yet" }

/** The family has as many unfinished cards as the server allows; [message] is the server's own sentence. */
class DraftLimitReached(message: String) : Exception(message)

/** A finished job whose card now waits for the server admin. */
fun jobWaiting(job: ImportJob): Boolean = !isRunning(job) && job.results.firstOrNull()?.status == "waiting"
