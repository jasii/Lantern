package app.lantern.player

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Everything that has to happen while a book plays, whether or not a screen is open: the listening report
 * (heartbeat online, stored listening offline), the account's volume cap, and the rest rules. It is owned by
 * [PlaybackService] and watches the service's own player, so a book started from a widget, a car or a tag is
 * counted and limited like one started in the app. The timing and ownership rules are in [ReporterMachine].
 *
 * The player is only touched on the main thread (its own thread). Network and disk work runs elsewhere, and the
 * heartbeat is a separate job, so a slow server never holds up the offline recording.
 */
class PlaybackReporter(
    context: Context,
    private val player: Player,
    private val api: LanternApi = LanternApi.shared(context),
    /**
     * The phone's own player, for the volume cap and the sleep fade. While a book is cast [player] drives the speaker
     * or TV, and the phone's volume must never be written to it. The same player when nothing can be cast.
     */
    private val phonePlayer: Player = player,
    /** Told when a rule clears playback or the person changes, so a cast ends with it. Null when nothing can be cast. */
    private val cast: CastHooks? = null,
) {
    private val appContext = context.applicationContext
    private val television = (appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
        ?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

    /** One per service, so the server sees a listening session as one device sitting. */
    private val sessionId = sessionPrefix(television) + UUID.randomUUID().toString().take(8)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // One thread keeps the offline recording in the order the ticks happened.
    private val recordExecutor = Executors.newSingleThreadExecutor()
    private val recordDispatcher = recordExecutor.asCoroutineDispatcher()
    private val offline = Offline.get(appContext)
    private val machine = ReporterMachine()
    private val heartbeatInFlight = AtomicBoolean(false)
    private val restCheckInFlight = AtomicBoolean(false)

    /** Whose volume cap was last applied; a different person starts from their own cap. */
    private var volumeUser: String? = null

    @Volatile private var cachedCard: LanternCard? = null
    @Volatile private var cachedFor: String? = null

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // A book starts: bring the volume down to the account's cap if it is above it.
            if (isPlaying) applyVolume(changed = false)
        }

        override fun onPlayerError(error: PlaybackException) {
            // The error still carries the server's answer here, so a refused stream is recognised directly.
            val owner = api.signedInUserId ?: return
            scope.launch {
                val rest = restFromPlaybackError(error) ?: withContext(Dispatchers.IO) { api.fetchRest(fresh = true).getOrNull() }
                if (rest != null && api.signedInUserId == owner) enforceRest(rest)
            }
        }
    }

    fun start() {
        player.addListener(listener)
        val every = reporterTickMs(television)
        scope.launch {
            while (isActive) {
                tick()
                delay(every)
            }
        }
    }

    fun stop() {
        player.removeListener(listener)
        scope.cancel()
        // Close any stretch of listening that is still open, then let the recording thread finish.
        recordExecutor.execute { offline.recordTick(null, 0, 0.0, false) }
        recordExecutor.shutdown()
    }

    private fun tick() {
        val signedIn = api.signedInUserId
        val input = ReporterInput(
            nowMs = SystemClock.elapsedRealtime(),
            signedInId = signedIn,
            mediaId = player.currentMediaItem?.mediaId,
            playing = player.isPlaying,
            offline = ConnectionState.offline,
            heartbeatInFlight = heartbeatInFlight.get(),
            restCheckInFlight = restCheckInFlight.get(),
        )
        val decision = machine.step(input)
        cast?.userNow(signedIn)
        if (decision.userChanged) onUserChanged(signedIn)
        if (decision.stop) clearPlayback()

        val ref = decision.record
        val positionMs = player.currentPosition.coerceAtLeast(0L)
        val playing = input.playing && ref != null
        // Offline, the listening is kept on this device and synced later; online the heartbeat counts it.
        recordOffline(ref, positionMs / 1000.0, playing)

        val owner = machine.ownerId
        decision.heartbeat?.let { if (owner != null) sendHeartbeat(it, owner, positionMs, player.duration) }
        if (decision.checkRest && owner != null) checkRest(owner)
    }

    private fun recordOffline(ref: MediaRef?, positionSec: Double, playing: Boolean) {
        scope.launch(recordDispatcher) {
            if (ref == null) offline.recordTick(null, 0, 0.0, false)
            else offline.recordTick(ref.slug, ref.track, positionSec, playing)
        }
    }

    private fun onUserChanged(id: String?) {
        cachedCard = null
        cachedFor = null
        val user = if (id == null) null else api.savedUser
        if (user == null) PlaybackRegistry.clear()
        // Loads the new person's downloads and rules, in line with the recording that follows. Without a screen
        // nobody else reads the download states that offline recording depends on, so they are loaded here.
        scope.launch(recordDispatcher) {
            offline.bind(user?.id, user?.role != "kid")
            if (user != null) offline.refresh()
        }
        applyVolume(changed = volumeUser != null && user != null && volumeUser != user.id)
        if (user != null) volumeUser = user.id
    }

    /** The phone caps the volume at the account's maximum; the TV never did, so it keeps its own volume. */
    private fun applyVolume(changed: Boolean) {
        if (television) return
        val user = api.savedUser ?: return
        val cap = volumeCap(user.maxVolume)
        val volume = volumeOnStart(SleepTimer.baseVolume, cap, changed)
        SleepTimer.baseVolume = volume
        // Never fight the sleep fade; it puts the volume back to this one when it ends.
        if (!SleepTimer.fading) phonePlayer.volume = if (changed) volume else minOf(phonePlayer.volume, volume)
    }

    private fun sendHeartbeat(ref: MediaRef, owner: String, positionMs: Long, playerDurationMs: Long) {
        heartbeatInFlight.set(true)
        scope.launch(Dispatchers.IO) {
            try {
                val card = cardFor(ref.slug, owner) ?: return@launch
                val track = card.tracks.firstOrNull { it.num == ref.track } ?: return@launch
                val durationMs = playerDurationMs.takeIf { it > 0 } ?: (track.duration * 1000).toLong()
                api.sendHeartbeat(
                    sessionId = sessionId,
                    card = card,
                    track = track,
                    positionSec = positionMs / 1000.0,
                    durationSec = durationMs / 1000.0,
                    state = "playing",
                    asUser = owner,
                )
            } finally {
                heartbeatInFlight.set(false)
            }
        }
    }

    private fun checkRest(owner: String) {
        restCheckInFlight.set(true)
        scope.launch {
            try {
                val rest = withContext(Dispatchers.IO) { api.fetchRest().getOrNull() }
                // The answer belongs to whoever was signed in when it was asked for.
                if (rest != null && api.signedInUserId == owner) enforceRest(rest)
            } finally {
                restCheckInFlight.set(false)
            }
        }
    }

    /** Quiet hours or the daily limit: pause, stop and drop the queue so nothing plays from the buffer. */
    private fun enforceRest(rest: Rest) {
        clearPlayback()
        PlaybackRestSignal.send(rest)
    }

    private fun clearPlayback() {
        player.pause()
        player.stop()
        player.clearMediaItems()
        cast?.playbackCleared()
    }

    /** The card behind [slug] for [owner]: the registry, then what is downloaded, then the library. */
    private suspend fun cardFor(slug: String, owner: String): LanternCard? {
        if (cachedFor == "$owner/$slug") cachedCard?.let { return it }
        val found = lookupCard(
            slug,
            listOf(
                { s -> PlaybackRegistry.find(owner, s) },
                { s -> offline.offlineLibrary().firstOrNull { it.slug == s } },
                { s -> api.fetchLibrary().getOrNull()?.firstOrNull { it.slug == s } },
            ),
        )
        if (found != null) {
            cachedCard = found
            cachedFor = "$owner/$slug"
        }
        return found
    }
}
