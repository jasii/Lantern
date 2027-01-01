package app.lantern.player

import java.time.Instant

// What the home screen widget shows, and when it is redrawn. No Android types here: the rules are tested on their own.

const val WIDGET_PICK_TEXT = "Pick a book in Lantern"
const val WIDGET_CHOOSE_TEXT = "Choose who's listening"
const val WIDGET_REST_TEXT = "It's rest time"
const val WIDGET_TRY_AGAIN_TEXT = "Couldn't start. Try again."

/** A refusal stays on the widget this long; the next redraw after that no longer shows it. */
const val WIDGET_MESSAGE_MS = 2 * 60_000L

/** While a book plays, the progress bar moves at most this often. */
const val WIDGET_PROGRESS_GAP_MS = 60_000L

/** The longest a start from the widget may take: Android only lets the tap start playback for a few seconds. */
const val WIDGET_START_TIMEOUT_MS = 8_000L

/** The book the widget shows, as it is stored. [cover] is a file name inside the widget's private folder. */
data class WidgetBook(
    val slug: String,
    val title: String,
    val subtitle: String,
    val fraction: Float,
    val playing: Boolean,
    val cover: String?,
)

/** Everything kept for the widget: whose it is, the book, and the last refusal with its time (wall clock). */
data class WidgetStored(
    val personId: String?,
    val book: WidgetBook?,
    val message: String? = null,
    val messageAt: Long = 0L,
)

/** What the widget draws. Nothing of a person is in [Choose]. */
sealed interface WidgetView {
    data object Choose : WidgetView
    data class Pick(val message: String?) : WidgetView
    data class Book(val book: WidgetBook, val message: String?) : WidgetView
}

/**
 * The view for a stored state. A stored book is shown only while the app would let that same person in: signed in,
 * past "Who's listening?" on a home device ([accessOpen], the car's rule), and stored for the person signed in now.
 * Anything else shows no title, cover or progress.
 */
fun widgetView(accessOpen: Boolean, signedInId: String?, stored: WidgetStored?, nowMs: Long): WidgetView {
    if (!accessOpen || signedInId == null) return WidgetView.Choose
    if (stored == null || stored.personId != signedInId) return WidgetView.Pick(null)
    val message = stored.message?.takeIf { it.isNotBlank() && nowMs - stored.messageAt in 0..WIDGET_MESSAGE_MS }
    val book = stored.book?.takeIf { isCarSlug(it.slug) } ?: return WidgetView.Pick(message)
    return WidgetView.Book(book, message)
}

/** What the play button does. */
sealed interface WidgetButton {
    data object OpenApp : WidgetButton
    data object Pause : WidgetButton
    data class Play(val slug: String) : WidgetButton
}

fun widgetButton(view: WidgetView): WidgetButton = when (view) {
    WidgetView.Choose, is WidgetView.Pick -> WidgetButton.OpenApp
    is WidgetView.Book -> if (view.book.playing) WidgetButton.Pause else WidgetButton.Play(view.book.slug)
}

/** The slug an incoming widget intent asks for, or null. The intent is not trusted: only a plain slug passes. */
fun widgetSlugFrom(raw: String?): String? = raw?.takeIf(::isCarSlug)

/** How far into the whole book the player is, from 0 to 1: the earlier tracks' lengths plus the position in this one. */
fun widgetFraction(trackSeconds: List<Double>, trackIdx: Int, positionSec: Double): Float {
    val total = trackSeconds.sumOf { it.coerceAtLeast(0.0) }
    if (total <= 0.0 || trackIdx !in trackSeconds.indices) return 0f
    val before = trackSeconds.take(trackIdx).sumOf { it.coerceAtLeast(0.0) }
    val within = positionSec.coerceIn(0.0, trackSeconds[trackIdx].coerceAtLeast(0.0))
    return ((before + within) / total).toFloat().coerceIn(0f, 1f)
}

/** The same for a book at rest: its saved place, or nothing when it has none. */
fun widgetFractionOf(card: LanternCard): Float {
    val p = card.progress ?: return 0f
    if (p.isFinished) return 1f
    val durations = card.tracks.map { it.duration }
    val idx = card.tracks.indexOfFirst { it.num == p.trackNum }
    if (idx < 0) return 0f
    return widgetFraction(durations, idx, p.positionSec)
}

/** The second line: the chapter for a book of several tracks, else the author. */
fun widgetSubtitle(author: String, trackTitle: String?, trackCount: Int): String =
    if (trackCount > 1 && !trackTitle.isNullOrBlank()) trackTitle.trim().take(80) else author.trim().take(80)

/** The book now in the player when it is this person's; otherwise the last book they listened to (still in progress). */
fun widgetPickBook(nowPlaying: WidgetBook?, last: WidgetBook?): WidgetBook? = nowPlaying ?: last

/** The book at rest for the widget: continue listening, most recent first. */
fun widgetLastCard(visible: List<LanternCard>): LanternCard? = continueListening(visible).firstOrNull()

/** What identifies a drawing apart from the progress bar: when it changes the widget is redrawn at once. */
fun widgetKey(personId: String?, book: WidgetBook?): String =
    listOf(personId.orEmpty(), book?.slug.orEmpty(), book?.title.orEmpty(), book?.subtitle.orEmpty(), book?.playing.toString(), book?.cover.orEmpty())
        .joinToString("|")

/** The last redraw: its [key] and when it happened (monotonic milliseconds). */
data class WidgetPush(val key: String, val atMs: Long)

/**
 * Whether to redraw. Always when something other than progress changed or nothing was drawn yet; a moving progress
 * bar only while [playing], and at most once per [WIDGET_PROGRESS_GAP_MS].
 */
fun widgetShouldPush(last: WidgetPush?, key: String, nowMs: Long, playing: Boolean): Boolean {
    if (last == null || last.key != key) return true
    return playing && nowMs - last.atMs >= WIDGET_PROGRESS_GAP_MS
}

/** The short text for a start that did not happen, or null when it started. */
fun widgetRefusalText(result: LaunchResult, now: Instant = Instant.now()): String? = when (result) {
    LaunchResult.Started -> null
    LaunchResult.SignedOut -> WIDGET_CHOOSE_TEXT
    is LaunchResult.Resting -> when (result.rest.reason) {
        RestReason.QUIET_HOURS -> WIDGET_REST_TEXT
        else -> restCopy(result.rest, now).title
    }
    LaunchResult.NotFound -> CAR_NOT_FOUND_TEXT
    is LaunchResult.NotAllowed -> result.message.take(120)
    LaunchResult.NotDownloaded -> CAR_NOT_DOWNLOADED_TEXT
    is LaunchResult.Failed -> result.message.take(120)
}
