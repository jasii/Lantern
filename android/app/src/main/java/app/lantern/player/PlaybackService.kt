package app.lantern.player

import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * The player's home, and the library the car browses (Android Auto). Everything the session did before stays: the
 * cast coordinator, starting a book while casting, the listening reporter, the sleep timer. The library callbacks
 * are in [CarLibrary]; one rule decides who may connect, call or browse ([CarLibrary.allowed]).
 */
class PlaybackService : MediaLibraryService() {
    private var mediaSession: MediaLibrarySession? = null
    private var carLibrary: CarLibrary? = null
    private var reporter: PlaybackReporter? = null
    private var cast: CastCoordinator? = null
    private var widgetPlayer: Player? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        // Downloaded audio first, then the streaming cache, then the network (with the sign-in header).
        val authorized = MediaCaches.playbackFactory(this)
        // Start on half a second of audio instead of the stock 2.5; wait longer only after a stall.
        val buffering = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                500,
                2_000,
            )
            .build()
        // Even volume sits in the audio sink ahead of speed and silence skipping, apart from the player volume.
        EvenVolume.enabled = LanternApi.shared(this).evenVolume
        val evenVolume = EvenVolumeProcessor { EvenVolume.currentDb() }
        val player = ExoPlayer.Builder(this, EvenVolumeRenderersFactory(this, evenVolume))
            .setLoadControl(buffering)
            .setMediaSourceFactory(DefaultMediaSourceFactory(authorized))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        EvenVolume.attach(player)

        // Where casting is available the session plays through a CastPlayer around the phone's player; anywhere else
        // (a TV, a phone without working Google Play services) it is the phone's player, as before casting existed.
        val coordinator = if (Casting.available) runCatching { CastCoordinator(this, player) }.getOrNull() else null
        cast = coordinator
        val sessionPlayer: Player = coordinator?.player ?: player
        widgetPlayer = sessionPlayer

        SleepTimer.attach(player, sessionPlayer)
        // Listening reports, the volume cap and the rest rules belong to the player, not to a screen.
        reporter = PlaybackReporter(this, sessionPlayer, phonePlayer = player, cast = coordinator).also { it.start() }
        val library = CarLibrary(this, coordinator).also { carLibrary = it }
        mediaSession = MediaLibrarySession.Builder(this, sessionPlayer, object : MediaLibrarySession.Callback {
            // Also covers controllers that reach the session without going through onGetSession.
            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo) =
                if (library.allowed(controller)) {
                    super.onConnect(session, controller)
                } else {
                    MediaSession.ConnectionResult.reject()
                }

            override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
                // A controller that left can no longer open covers.
                if (controller.packageName != packageName) CoverGrants.revokePackage(this@PlaybackService, controller.packageName)
            }

            // While casting, a book is started with the device's own links (made by the server), never the phone's addresses.
            // From outside this app (a car, the system) a request is only ever an ID of ours or search text: see CarLibrary.
            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: List<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
                if (!carCallerIsSelf(controller.packageName, packageName)) {
                    library.onSetMediaItemsFromOutside(mediaSession, controller, mediaItems, startIndex)
                } else if (coordinator != null && coordinator.casting()) coordinator.resolve(mediaItems, startIndex, startPositionMs)
                else super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)

            // Nothing is added to a cast queue from outside: the converter would refuse the phone's addresses anyway.
            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: List<MediaItem>,
            ): ListenableFuture<List<MediaItem>> =
                if (coordinator != null && coordinator.casting()) Futures.immediateFailedFuture(UnsupportedOperationException("Not while casting"))
                else if (!carCallerIsSelf(controller.packageName, packageName)) library.onAddMediaItemsFromOutside(mediaSession, controller, mediaItems)
                else super.onAddMediaItems(mediaSession, controller, mediaItems)

            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                isForPlayback: Boolean,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = library.onPlaybackResumption(mediaSession, controller)

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<MediaItem>> = library.onGetLibraryRoot(browser, params)

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String,
            ): ListenableFuture<LibraryResult<MediaItem>> = library.onGetItem(browser, mediaId)

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = library.onGetChildren(browser, parentId, page, pageSize)

            override fun onSubscribe(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<Void>> = library.onSubscribe(browser, parentId)

            override fun onUnsubscribe(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
            ): ListenableFuture<LibraryResult<Void>> = library.onUnsubscribe(browser)

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<Void>> = library.onSearch(session, browser, query, params)

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = library.onGetSearchResult(browser, query, page, pageSize)
        })
            // Tapping the media notification opens the app (the leanback launch activity on a television).
            .setSessionActivity(sessionActivity(this))
            .build().also { library.attach(it) }
        // The home screen widget follows this player (the cast while casting).
        WidgetSync.attach(sessionPlayer)
    }

    // Only this app, the system (notification, headset) and Android Auto (a system app) may control playback.
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaSession?.takeIf { carLibrary?.allowed(controllerInfo) == true }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        widgetPlayer?.let { WidgetSync.detach(it) }
        widgetPlayer = null
        reporter?.stop()
        reporter = null
        cast?.release()
        cast = null
        SleepTimer.detach()
        carLibrary?.release()
        carLibrary = null
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
