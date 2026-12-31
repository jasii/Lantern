package app.lantern.player

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.cancellation.CancellationException

const val CANT_REACH_TEXT = "Can't reach Lantern. Check your connection and try again."
const val TOO_SLOW_TEXT = "Lantern is taking too long to answer. Try again."

/** The status code at the end of a message such as "Failed (503)" or "Library fetch failed (500)", else null. */
private val STATUS_ONLY = Regex("""^[A-Za-z' ]{0,40}\((\d{3})\)\.?$""")

/** A plain sentence for an HTTP error that came without a detail from the server. */
fun httpStatusText(code: Int): String = when {
    code == 401 -> "You were signed out. Sign in again."
    code == 403 -> "You can't do that here."
    code == 404 -> "Lantern couldn't find that."
    code == 408 -> TOO_SLOW_TEXT
    code == 413 -> "That is too big to send."
    code == 429 -> "Too many tries. Wait a moment and try again."
    code in 500..599 -> "Lantern ran into a problem. Try again in a moment."
    else -> "That didn't work. Try again."
}

private fun looksLikeTimeout(text: String): Boolean {
    val t = text.lowercase()
    return "timeout" in t || "timed out" in t
}

private fun looksLikeNoConnection(text: String): Boolean {
    val t = text.lowercase()
    return "failed to connect" in t || "unable to resolve host" in t || "no address associated" in t ||
        "network is unreachable" in t || "connection reset" in t || "connection refused" in t ||
        "software caused connection abort" in t || "unexpected end of stream" in t || "ssl" in t && "handshake" in t
}

/**
 * Words for a person from any failure: a lost or slow connection gets one fixed sentence, a sentence the server
 * wrote passes through, and a bare HTTP status becomes a plain line. [fallback] is used when there is nothing to say.
 * Callers must rethrow cancellation themselves; it is never turned into text here.
 */
fun friendlyError(e: Throwable?, fallback: String = "That didn't work. Try again."): String {
    if (e == null) return fallback
    if (e is CancellationException) return fallback
    if (e is SessionExpired) return "You were signed out. Sign in again."
    if (e is ApiStatusError) {
        if (e.status == 0) return CANT_REACH_TEXT
        if (e.detail.isNotBlank()) return e.detail
        return friendlyFromMessage(e.message, fallback, e.status)
    }
    if (e is FamilyException) return friendlyFromMessage(e.message, fallback, e.code)
    if (e is SocketTimeoutException || e is InterruptedIOException) return TOO_SLOW_TEXT
    if (e is UnknownHostException || e is SocketException || e is SSLException) return CANT_REACH_TEXT
    val message = e.message
    if (e is IOException) {
        if (message != null && looksLikeTimeout(message)) return TOO_SLOW_TEXT
        // A message the app wrote itself (for example "Couldn't read the file") is worth keeping.
        return if (message != null && !looksLikeNoConnection(message) && !looksLikeTimeout(message) && STATUS_ONLY.matchEntire(message.trim()) == null && isOwnSentence(message)) message else CANT_REACH_TEXT
    }
    return friendlyFromMessage(message, fallback, null)
}

/** True for a full sentence, which the app or server wrote, and not a raw exception name or a code. */
private fun isOwnSentence(message: String): Boolean = message.isNotBlank() && message.first().isUpperCase() && message.trim().length > 12

private fun friendlyFromMessage(message: String?, fallback: String, status: Int?): String {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return status?.let(::httpStatusText) ?: fallback
    if (looksLikeTimeout(text)) return TOO_SLOW_TEXT
    if (looksLikeNoConnection(text)) return CANT_REACH_TEXT
    STATUS_ONLY.matchEntire(text)?.let { return httpStatusText(it.groupValues[1].toInt()) }
    return text
}

/** True when the failure just means the network is down or slow, so offering "Try again" makes sense. */
fun isConnectionProblem(e: Throwable?): Boolean {
    val text = friendlyError(e)
    return text == CANT_REACH_TEXT || text == TOO_SLOW_TEXT
}
