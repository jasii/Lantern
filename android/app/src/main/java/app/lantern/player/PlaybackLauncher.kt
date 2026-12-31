package app.lantern.player

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The one way a book is put into the player: the queue, the saved speed, play. The screens and
 * [PlaybackLauncher] both use it. The card is also remembered for the playback service, which sends the
 * listening reports. Call on the main thread, with a player or a controller.
 *
 * [repeatMode] is the repeat mode of the book just started (a card linked with "Repeat when it ends" passes
 * REPEAT_MODE_ALL; a track of the book already loaded passes what it has, see [repeatModeForStart]). Repeat is always set
 * here, so it belongs to the book just started and never carries over from a different one.
 */
fun Player.playLanternCard(api: LanternApi, card: LanternCard, startTrackIdx: Int, startPosMs: Long = 0L, repeatMode: Int = Player.REPEAT_MODE_OFF, play: Boolean = true) {
    PlaybackRegistry.note(api.signedInUserId, card)
    // One item per track; chapter tracks are clips of one file.
    setMediaItems(lanternMediaItems(card), startTrackIdx, startPosMs)
    this.repeatMode = repeatMode
    prepare()
    // Stories books keep their chosen speed; every other book resets to 1x.
    setPlaybackSpeed(api.speedFor(card))
    if (play) play()
}

/** Repeat for a book just started: the whole book, or nothing. */
fun repeatModeOf(repeat: Boolean): Int = if (repeat) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF

/** The outcome of the checks before a start: the book and where to begin, or why nothing starts. */
sealed interface LaunchDecision {
    data class Go(val card: LanternCard, val trackIdx: Int, val posMs: Long) : LaunchDecision
    data class Stop(val result: LaunchResult) : LaunchDecision
}

/** Starts a book from its slug for callers with no screen: a widget, a car, a tag. */
object PlaybackLauncher {
    /**
     * Plays [slug] from [trackIdx] and [posMs], or from where the person left off when those are null. The same
     * checks as the screens come first: signed in, quiet hours and the daily limit, a child's shelf and story
     * lock, and (offline) whether the book is on the device. Nothing starts unless they pass. [repeat] repeats the book.
     */
    suspend fun play(context: Context, slug: String, trackIdx: Int? = null, posMs: Long? = null, repeat: Boolean = false): LaunchResult {
        val app = context.applicationContext
        return when (val decision = decide(app, slug, trackIdx, posMs)) {
            is LaunchDecision.Stop -> decision.result
            is LaunchDecision.Go -> runCatching { start(app, LanternApi.shared(app), decision.card, decision.trackIdx, decision.posMs, repeat) }
                .fold({ LaunchResult.Started }, { LaunchResult.Failed(friendlyError(it)) })
        }
    }

    /**
     * [play] for a caller that shows what is playing (the widget): when the player already holds this book, it is
     * resumed where it is instead of loading it again. The same checks come first. While casting the session's player
     * is the cast, so this resumes the cast.
     */
    suspend fun playOrResume(context: Context, slug: String): LaunchResult {
        val app = context.applicationContext
        return when (val decision = decide(app, slug)) {
            is LaunchDecision.Stop -> decision.result
            is LaunchDecision.Go -> runCatching {
                val controller = connect(app)
                try {
                    withContext(Dispatchers.Main.immediate) {
                        val loaded = parseMediaRef(controller.currentMediaItem?.mediaId)?.slug
                        if (loaded == slug && controller.mediaItemCount > 0 && controller.playbackState != Player.STATE_ENDED) {
                            controller.play()
                        } else {
                            // The loaded book (ended, or an empty queue) keeps its repeat; another book starts with none.
                            val mode = repeatModeForStart(loaded, slug, controller.repeatMode)
                            controller.playLanternCard(LanternApi.shared(app), decision.card, decision.trackIdx, decision.posMs, mode)
                        }
                    }
                } finally {
                    controller.release()
                }
            }.fold({ LaunchResult.Started }, { LaunchResult.Failed(friendlyError(it)) })
        }
    }

    /** Pauses whatever the playback service plays (the cast, while casting). */
    suspend fun pause(context: Context) {
        val app = context.applicationContext
        val controller = connect(app)
        try {
            withContext(Dispatchers.Main.immediate) { controller.pause() }
        } finally {
            controller.release()
        }
    }

    /**
     * The checks of [play] without the start: the one decision path. A caller that has its own way of putting the
     * queue in the player (the car's session callback) uses this and then does exactly what [play] would have done.
     */
    suspend fun decide(context: Context, slug: String, trackIdx: Int? = null, posMs: Long? = null): LaunchDecision {
        fun stop(r: LaunchResult) = LaunchDecision.Stop(r)
        val app = context.applicationContext
        val api = LanternApi.shared(app)
        val user = api.savedUser
        if (user == null || api.signedInUserId != user.id) return stop(LaunchResult.SignedOut)
        val offline = Offline.get(app)
        withContext(Dispatchers.IO) { offline.bind(user.id, user.role != "kid") }

        val library = api.fetchLibrary()
        if (library.exceptionOrNull() is SessionExpired) return stop(LaunchResult.SignedOut)
        val cards = library.getOrNull()
        val rest = api.fetchRest().also { if (it.exceptionOrNull() is SessionExpired) return stop(LaunchResult.SignedOut) }.getOrNull()
        // A child whose rules could not be read must not play: unknown rules are not "no rules".
        val me = if (user.role == "kid") api.fetchMe().also { if (it.exceptionOrNull() is SessionExpired) return stop(LaunchResult.SignedOut) } else null
        if (me != null && me.isFailure) return stop(LaunchResult.Failed(friendlyError(me.exceptionOrNull())))
        val childRules = me?.getOrNull()?.childRules
        // A change of person while the checks ran must not start a book for the wrong one.
        if (api.signedInUserId != user.id) return stop(LaunchResult.SignedOut)

        val card = cards?.firstOrNull { it.slug == slug }
        val offlineNow = ConnectionState.offline
        val facts = LaunchFacts(
            signedIn = true,
            card = card,
            loadFailure = library.exceptionOrNull()?.let { friendlyError(it) },
            rest = rest,
            childRules = childRules,
            shelfSlugs = cards.orEmpty().map { it.slug }.toSet(),
            offline = offlineNow,
            downloaded = offlineNow && withContext(Dispatchers.IO) { offline.offlineLibrary().any { it.slug == slug } },
            trackIdx = trackIdx,
            posMs = posMs,
        )
        val plan = planLaunch(slug, facts)
        if (plan is LaunchPlan.End) return stop(plan.result)
        plan as LaunchPlan.Go
        return LaunchDecision.Go(card!!, plan.trackIdx, plan.posMs)
    }

    /** Connects a controller to the playback service, starts the book, and lets the controller go. */
    private suspend fun start(app: Context, api: LanternApi, card: LanternCard, trackIdx: Int, posMs: Long, repeat: Boolean) {
        val controller = connect(app)
        try {
            withContext(Dispatchers.Main.immediate) { controller.playLanternCard(api, card, trackIdx, posMs, repeatModeOf(repeat)) }
        } finally {
            controller.release()
        }
    }

    private suspend fun connect(app: Context): MediaController = withContext(Dispatchers.Main.immediate) {
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        suspendCancellableCoroutine { cont ->
            future.addListener({
                runCatching { future.get() }.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
            }, ContextCompat.getMainExecutor(app))
            cont.invokeOnCancellation { MediaController.releaseFuture(future) }
        }
    }
}
