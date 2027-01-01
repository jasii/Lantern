package app.lantern.player

import android.content.Context
import android.widget.Toast
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** What the reporter tells the cast side: playback was cleared by a rule, and who is signed in at each tick. */
interface CastHooks {
    /** Quiet hours, the daily limit, a sign-out or a change of person stopped playback: the cast ends too. */
    fun playbackCleared()

    /** The signed-in person at this tick; a cast started by somebody else ends. */
    fun userNow(id: String?)
}

/** The server's cast session behind what the receiver plays. [token] is the sign-in it was made under, for ending it later. */
private class ServerSession(val info: CastSessionInfo, val slug: String, val token: String?)

/**
 * Casting inside the playback service: a [CastPlayer] around the phone's ExoPlayer, and everything that has to
 * happen when a book moves to a speaker or TV and back.
 *
 * Moving to a device: the phone is paused first and remembers book, track, position, speed and play state. Nothing
 * is sent to the device until the app has checked the person may cast to it and the server has made a cast session
 * (per-track links the device can open without our sign-in). Then the book is set on the device at the same place
 * and resumes. If the check or the server says no, the cast ends and the phone is back, paused, at the same place,
 * with the reason shown.
 *
 * Moving back: the phone gets its normal items again (never a cast link), at the same track, position and speed,
 * and stays paused. Every way back ends up in the same transfer: stopping the cast, picking the phone in the
 * system's output switcher, a lost connection, or the cast being refused.
 *
 * Every request that waits on the server takes a number from [gate]; an answer for an older number is dropped.
 */
class CastCoordinator(context: Context, private val local: ExoPlayer) : CastHost, CastHooks {
    private val app = context.applicationContext
    private val api = LanternApi.shared(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = RequestGate()
    /** Numbers the check of a new device session apart from [gate], so it never cancels the move it runs beside. */
    private val sessionGate = RequestGate()

    // State comes before the player: Media3 may call the transfer callback while it builds the player.
    private var server: ServerSession? = null
    /** Where the phone was when the book moved to a device; used when the device has nothing of ours to read back. */
    private var pending: CastHandoff? = null
    private var restoreOnEnd = true
    private var renewed = false
    private var owner: String? = null

    private val remote: RemoteCastPlayer = RemoteCastPlayer.Builder(app)
        .setMediaItemConverter(LanternCastConverter())
        .build()

    /** The player the session uses: the phone's player while nothing is cast, the device's while casting. */
    val player: CastPlayer = CastPlayer.Builder(app)
        .setLocalPlayer(local)
        .setRemotePlayer(remote)
        .setTransferCallback { source, target -> if (target === remote) movingToDevice(source) else movingToPhone(source) }
        .build()

    private val listener = object : Player.Listener {
        override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = capDeviceVolume()

        override fun onPlayerError(error: PlaybackException) {
            if (Casting.isCasting) renewLinks()
        }
    }

    init {
        player.addListener(listener)
        Casting.host = this
        // A cast the app finds already running (after it was killed): it is checked like a new one.
        Casting.currentDevice(app)?.let { if (player.isCastSessionAvailable) onSessionBegan(it) }
    }

    fun release() {
        player.removeListener(listener)
        if (Casting.host === this) Casting.host = null
        gate.invalidate()
        endServerSession()
        scope.cancel()
    }

    // ---- Who may cast ----

    private fun isChild(): Boolean = api.savedUser?.role == "kid"

    /** The person's casting rights, read fresh. A child with no answer (offline, older server) may not cast. */
    private suspend fun rightsNow(): CastRights = withContext(Dispatchers.IO) {
        val user = api.savedUser ?: return@withContext CastRights(adult = false)
        if (user.role != "kid") return@withContext ADULT_CAST_RIGHTS
        val mode = api.fetchMe().getOrNull()?.childRules?.castMode
        val devices = if (mode == CAST_CHOSEN) api.fetchCastDevices().getOrNull()?.devices else null
        castRightsOf(false, mode, devices)
    }

    private fun say(text: String) {
        Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    }

    private fun refusalText(error: Throwable): String =
        if (error is IOException || ConnectionState.offline) CAST_OFFLINE_TEXT else castRefusalText(error.message) ?: friendlyError(error, "Couldn't start casting.")

    // ---- Device session events ----

    override fun onSessionBegan(device: CastDeviceInfo) {
        if (owner == null) owner = api.signedInUserId
        if (!isChild()) return
        // A child's session is held quiet until the rules say yes, whoever started it.
        val wasPlaying = player.isCastSessionAvailable && player.playWhenReady
        if (player.isCastSessionAvailable) player.pause()
        val id = sessionGate.next()
        scope.launch {
            val rights = rightsNow()
            if (!sessionGate.isCurrent(id)) return@launch
            if (castAllowed(rights, device.deviceId)) {
                if (wasPlaying && player.isCastSessionAvailable) player.play()
            } else {
                say("This profile can't cast to that device")
                endCast(restore = true)
            }
        }
    }

    override fun onSessionEnded() {
        gate.invalidate()
        sessionGate.invalidate()
        endServerSession()
        renewed = false
        owner = null
    }

    /** Ends the cast session and the receiver's app. [restore] says whether the phone gets the book back (paused). */
    private fun endCast(restore: Boolean) {
        restoreOnEnd = restore
        Casting.stopCasting(app)
    }

    // ---- CastHooks, from the reporter ----

    override fun playbackCleared() {
        if (!Casting.isCasting) return
        // A rule stopped it: nothing goes back to the phone either.
        gate.invalidate()
        sessionGate.invalidate()
        endCast(restore = false)
        endServerSession()
    }

    override fun userNow(id: String?) {
        if (!Casting.isCasting) return
        val started = owner
        if (started == null) owner = id
        else if (started != id) {
            player.pause()
            player.stop()
            player.clearMediaItems()
            playbackCleared()
        }
    }

    // ---- The two ways a transfer goes ----

    private fun movingToDevice(source: Player) {
        // The phone goes quiet first, whatever happens next.
        val handoff = castHandoffOf(
            source.currentMediaItem?.mediaId, source.currentPosition, source.playbackParameters.speed, source.playWhenReady, source.repeatMode,
        )
        source.pause()
        pending = handoff
        restoreOnEnd = true
        renewed = false
        owner = api.signedInUserId
        val device = Casting.currentDevice(app)
        // The device is sent nothing here: the rights and the server's links come first.
        val id = gate.next()
        scope.launch {
            val rights = rightsNow()
            if (!gate.isCurrent(id)) return@launch
            if (device == null || !castAllowed(rights, device.deviceId)) {
                say(if (isChild()) "This profile can't cast to that device" else "Couldn't tell which device this is.")
                endCast(restore = true)
                return@launch
            }
            // Connected with nothing playing: the next book started goes through onSetMediaItems.
            val h = handoff ?: return@launch
            val made = makeSession(h.slug, device)
            if (!gate.isCurrent(id)) {
                made.getOrNull()?.let { endOnServer(ServerSession(it, h.slug, api.token)) }
                return@launch
            }
            val info = made.getOrElse {
                say(refusalText(it))
                endCast(restore = true)
                return@launch
            }
            if (!putOnDevice(info, h)) {
                endOnServer(ServerSession(info, h.slug, api.token))
                say("Couldn't start casting.")
                endCast(restore = true)
            }
        }
    }

    private fun movingToPhone(source: Player) {
        gate.invalidate()
        val read = castHandoffOf(
            source.currentMediaItem?.mediaId, source.currentPosition, source.playbackParameters.speed, source.playWhenReady, source.repeatMode,
        )
        val handoff = if (restoreOnEnd) read ?: pending else null
        pending = null
        restoreOnEnd = true
        endServerSession()
        // Whatever the phone held from before is not what it should start from now.
        local.clearMediaItems()
        if (handoff != null) restorePhone(handoff)
    }

    /** Puts the book back on the phone at the handoff's place, paused. */
    private fun restorePhone(handoff: CastHandoff) {
        val signedIn = api.signedInUserId
        val known = PlaybackRegistry.find(signedIn, handoff.slug)
        if (known != null) {
            applyToPhone(known, handoff)
            return
        }
        scope.launch {
            val card = lookupCard(
                handoff.slug,
                listOf(
                    { s -> PlaybackRegistry.find(signedIn, s) },
                    { s -> withContext(Dispatchers.IO) { Offline.get(app).offlineLibrary().firstOrNull { it.slug == s } } },
                    { s -> withContext(Dispatchers.IO) { api.fetchLibrary().getOrNull()?.firstOrNull { it.slug == s } } },
                ),
            )
            // Somebody may have started casting again or changed person while the book was looked up.
            if (card != null && !Casting.isCasting && api.signedInUserId == signedIn) applyToPhone(card, handoff)
        }
    }

    private fun applyToPhone(card: LanternCard, handoff: CastHandoff) {
        val items = lanternMediaItems(card)
        local.setMediaItems(items, handoffTrackIndex(handoff, card.tracks.map { it.num }), handoff.positionMs)
        local.repeatMode = handoff.repeatMode
        local.setPlaybackSpeed(handoff.speed)
        local.prepare()
        // No sound from the phone nobody asked for.
        local.playWhenReady = false
    }

    // ---- Starting a book while casting ----

    /** True while the session's player is the cast device's, so a start request must be answered with cast links. */
    fun casting(): Boolean = player.isCastSessionAvailable || Casting.isCasting

    /**
     * The answer to a start request while casting: the phone's items are swapped for the device's links, at the
     * same track and position. A request that has been overtaken by a newer one is cancelled.
     */
    fun resolve(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        val ids = mediaItems.map { it.mediaId }
        val slug = slugOfMediaId(ids.getOrNull(startIndex.coerceAtLeast(0)))
        val position = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs
        val id = gate.next()
        owner = api.signedInUserId
        renewed = false
        if (slug == null) {
            result.setException(IllegalArgumentException("Nothing to cast"))
            return result
        }
        scope.launch {
            val device = Casting.currentDevice(app)
            val rights = rightsNow()
            if (!gate.isCurrent(id)) { result.cancel(false); return@launch }
            if (device == null || !castAllowed(rights, device.deviceId)) {
                val text = if (isChild()) "This profile can't cast to that device" else "Couldn't tell which device this is."
                say(text)
                result.setException(IllegalStateException(text))
                endCast(restore = true)
                return@launch
            }
            val made = makeSession(slug, device)
            if (!gate.isCurrent(id)) {
                made.getOrNull()?.let { endOnServer(ServerSession(it, slug, api.token)) }
                result.cancel(false)
                return@launch
            }
            val info = made.getOrElse {
                val text = refusalText(it)
                say(text)
                result.setException(IllegalStateException(text))
                endCast(restore = true)
                return@launch
            }
            val specs = castItemSpecs(slug, info, api.serverUrl)
            val start = castStartIndex(slug, ids, startIndex, info)
            if (specs == null || start == null) {
                endOnServer(ServerSession(info, slug, api.token))
                say("Couldn't start casting.")
                result.setException(IllegalStateException("Couldn't start casting."))
                endCast(restore = true)
                return@launch
            }
            // The book now playing owns the server session; the one before it is ended.
            endServerSession()
            server = ServerSession(info, slug, api.token)
            result.set(MediaSession.MediaItemsWithStartPosition(specs.map { it.toMediaItem() }, start, position))
        }
        return result
    }

    // ---- Putting a book on the device ----

    private suspend fun makeSession(slug: String, device: CastDeviceInfo): Result<CastSessionInfo> {
        if (ConnectionState.offline) return Result.failure(IOException(CAST_OFFLINE_TEXT))
        return withContext(Dispatchers.IO) { runCatching { api.startCastSessionBlocking(slug, device.deviceId, device.name) } }
    }

    /** Sets the book's cast items on the device at the handoff's place and carries on as the phone was. False if the links are unusable. */
    private fun putOnDevice(info: CastSessionInfo, handoff: CastHandoff): Boolean {
        val specs = castItemSpecs(handoff.slug, info, api.serverUrl) ?: return false
        val start = info.tracks.indexOfFirst { it.num == handoff.trackNum }.coerceAtLeast(0)
        if (!player.isCastSessionAvailable) return false
        endServerSession()
        server = ServerSession(info, handoff.slug, api.token)
        player.setMediaItems(specs.map { it.toMediaItem() }, start, handoff.positionMs)
        player.repeatMode = handoff.repeatMode
        player.setPlaybackSpeed(
            castSpeed(handoff.speed, RemoteCastPlayer.MIN_SPEED_SUPPORTED, RemoteCastPlayer.MAX_SPEED_SUPPORTED),
        )
        player.prepare()
        player.playWhenReady = handoff.playWhenReady
        pending = null
        capDeviceVolume()
        return true
    }

    /** Links that ran out: one new session at the same place, once. */
    private fun renewLinks() {
        val current = server ?: return
        val nowSec = System.currentTimeMillis() / 1000
        if (!shouldRenewLink(renewed, nowSec, current.info.expiresAtSec)) return
        renewed = true
        val handoff = castHandoffOf(player.currentMediaItem?.mediaId, player.currentPosition, player.playbackParameters.speed, true, player.repeatMode) ?: return
        val device = Casting.currentDevice(app) ?: return
        val id = gate.next()
        scope.launch {
            val made = makeSession(handoff.slug, device)
            if (!gate.isCurrent(id)) {
                made.getOrNull()?.let { endOnServer(ServerSession(it, handoff.slug, api.token)) }
                return@launch
            }
            val info = made.getOrElse { say(refusalText(it)); return@launch }
            if (!putOnDevice(info, handoff)) endOnServer(ServerSession(info, handoff.slug, api.token))
        }
    }

    // ---- The receiver's volume ----

    /** The receiver's volume never goes above the account's cap, whoever raised it (the app, the keys, the device). */
    private fun capDeviceVolume() {
        if (!Casting.isCasting || !player.isCommandAvailable(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS)) return
        val max = api.savedUser?.maxVolume ?: 100
        castVolumeCorrection(player.deviceVolume, max)?.let { player.setDeviceVolume(it, 0) }
    }

    // ---- The server's side ----

    private fun endServerSession() {
        val old = server ?: return
        server = null
        endOnServer(old)
    }

    /** Best effort, off the main thread; a session the server cannot reach any more runs out by itself. */
    private fun endOnServer(session: ServerSession) {
        endOnServer(session.info.id, session.token)
    }

    private fun endOnServer(id: String, token: String?) {
        // Not tied to [scope], which is cancelled on release: the call still goes out.
        Thread { runCatching { api.endCastSessionBlocking(id, token) } }.start()
    }
}
