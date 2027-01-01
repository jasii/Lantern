package app.lantern.player

import android.app.PendingIntent
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.SystemClock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** Sent by the widget to open Lantern on one book. Only a plain slug in [EXTRA_WIDGET_SLUG] is read from it. */
const val ACTION_OPEN_BOOK = "app.lantern.player.action.OPEN_BOOK"
const val EXTRA_WIDGET_SLUG = "slug"

fun isTelevisionUi(context: Context): Boolean =
    (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

/** An explicit intent for the app's launch activity: the leanback one on a television, the ordinary one elsewhere. */
fun appLaunchIntent(context: Context, television: Boolean = isTelevisionUi(context)): Intent {
    val pm = context.packageManager
    val found = if (television) pm.getLeanbackLaunchIntentForPackage(context.packageName) else pm.getLaunchIntentForPackage(context.packageName)
    val intent = found ?: Intent(Intent.ACTION_MAIN).addCategory(if (television) Intent.CATEGORY_LEANBACK_LAUNCHER else Intent.CATEGORY_LAUNCHER)
    if (intent.component == null) intent.setClass(context, if (television) TvActivity::class.java else MainActivity::class.java)
    return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** What tapping the media notification opens: the app. Immutable and explicit. */
fun sessionActivity(context: Context): PendingIntent =
    PendingIntent.getActivity(context, 0, appLaunchIntent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

/**
 * A tap on the widget's cover or title: open the app on one book. The intent is untrusted, so the only thing taken
 * from it is a plain slug; the screen shows the book only if it is in the library of the person using the app, and
 * nothing starts to play. A request that arrives while "Who's listening?" is showing is dropped by the screen.
 */
object OpenBookRequests {
    private val channel = Channel<String>(1, BufferOverflow.DROP_OLDEST)
    val slugs: Flow<String> = channel.receiveAsFlow()

    /** Returns true when [intent] was a widget request (valid or not). */
    fun onIntent(intent: Intent?): Boolean {
        if (intent?.action != ACTION_OPEN_BOOK) return false
        widgetSlugFrom(runCatching { intent.getStringExtra(EXTRA_WIDGET_SLUG) }.getOrNull())?.let { channel.trySend(it) }
        return true
    }
}

/** Text shared to Lantern: the YouTube link found in it, or null, and when it arrived. */
data class SharedLink(val url: String?, val at: Long)

/**
 * "Share" to Lantern from another app. The text is untrusted: only the first YouTube link is taken from it, and it
 * can only open the YouTube page and look that link up. The screen decides who may see it.
 */
object ShareRequests {
    private val channel = Channel<SharedLink>(1, BufferOverflow.DROP_OLDEST)
    val links: Flow<SharedLink> = channel.receiveAsFlow()

    /** Returns true when [intent] was shared text (with a link or not). */
    fun onIntent(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return false
        val text = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()
        channel.trySend(SharedLink(youtubeLinkIn(text), SystemClock.elapsedRealtime()))
        return true
    }
}
