package app.lantern.player

const val ADD_TO_LIBRARY = "Add to library"
const val ORIGINAL_CARD_NEEDS_UPDATE = "Your Lantern server needs an update before it can add original cards."
const val ORIGINAL_CARD_ADD_FAILED = "Couldn't add the book. Try again."

/** What the server said to "Add to library". */
sealed interface OriginalCardAnswer {
    data class Started(val jobId: String, val cardId: String) : OriginalCardAnswer
    /** The card's own book is in the library already; nothing was started. */
    data class Exists(val cardId: String, val slug: String, val title: String) : OriginalCardAnswer
    /** The family's copy of this card, or its request for the book, is already waiting; nothing was started. */
    data class Waiting(val cardId: String, val submissionId: String) : OriginalCardAnswer
    data class Failed(val message: String) : OriginalCardAnswer
    data object SignedOut : OriginalCardAnswer
}

/** The link waiting to be sent: handed out once, so nothing keeps it after the request. */
class PendingCardLink(private var link: String?) {
    fun take(): String? = link.also { link = null }
    override fun toString() = "PendingCardLink"
}

/** A successful answer: started, or the book exists. Anything else reads as a failure. */
fun parseOriginalCardAnswer(root: Map<String, Any?>): OriginalCardAnswer {
    fun text(key: String) = (root[key] as? String).orEmpty()
    return when {
        root["exists"] == true && text("slug").isNotBlank() -> OriginalCardAnswer.Exists(text("cardId"), text("slug"), text("title"))
        root["status"] == "waiting" -> OriginalCardAnswer.Waiting(text("cardId"), text("submissionId"))
        text("jobId").isNotBlank() -> OriginalCardAnswer.Started(text("jobId"), text("cardId"))
        else -> OriginalCardAnswer.Failed(ORIGINAL_CARD_ADD_FAILED)
    }
}

fun originalCardFailure(status: Int, detail: String): String = when (status) {
    0 -> CANT_REACH_TEXT
    404, 405 -> ORIGINAL_CARD_NEEDS_UPDATE
    400, 403, 409 -> detail.ifBlank { ORIGINAL_CARD_ADD_FAILED }
    else -> ORIGINAL_CARD_ADD_FAILED
}

/** The slug of the book a finished job added, or null when it added none. */
fun originalCardSlug(job: ImportJob): String? =
    if (isRunning(job)) null else job.results.firstOrNull { it.status == "created" }?.slug?.takeIf { it.isNotBlank() }
