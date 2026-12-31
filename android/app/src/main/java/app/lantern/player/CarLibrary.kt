package app.lantern.player

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The car's view of the app: the browse tree, search, and starting a book from the car, answered by the playback
 * service's library session. The rules are in `CarLogic.kt`; starting a book goes through the same checks as the
 * widget and NFC tags ([PlaybackLauncher.decide]).
 *
 * Every entry point first asks [allowed]: this app, a controller the system trusts, or Android Auto itself while it
 * is a system app. A car may only ask for our own library IDs. Whatever it supplies besides an ID or search text
 * (a link, details) is never used, and everything handed back to it is checked ([safe]).
 */
@OptIn(UnstableApi::class)
class CarLibrary(
    private val context: Context,
    private val cast: CastCoordinator?,
) {
    private val source = CarSource.shared(context)
    private val authority = coverAuthority(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private var session: MediaLibrarySession? = null

    private val prefs: SharedPreferences = context.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE)
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "user_id" || key == "auth_token" || key == "offline_person" || key == "family_token") main.post(personChangedRunnable)
    }
    private val personChangedRunnable = Runnable {
        // Whoever was connected may not read the next person's covers; they are granted again with the next browse.
        CoverGrants.revokeAll(context)
        source.personChanged()
    }
    private val sourceListener: () -> Unit = { scope.launch { announce() } }
    private val choiceListener: () -> Unit = { main.post(personChangedRunnable) }

    /** Starts watching for changes; call once the session exists. */
    fun attach(librarySession: MediaLibrarySession) {
        session = librarySession
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        source.onChanged(sourceListener)
        ProfileChoice.listen(choiceListener)
    }

    fun release() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        source.removeOnChanged(sourceListener)
        ProfileChoice.unlisten(choiceListener)
        main.removeCallbacks(personChangedRunnable)
        CoverGrants.revokeAll(context)
        session = null
        scope.cancel()
    }

    /** The one rule for who may connect or call: used by onConnect, onGetSession and every callback below. */
    fun allowed(controller: MediaSession.ControllerInfo): Boolean = carControllerAllowed(context, source, controller)

    private fun isSelf(controller: MediaSession.ControllerInfo) = carCallerIsSelf(controller.packageName, context.packageName)

    /** Tells every controller that watches a folder that its children may have changed. */
    private suspend fun announce() {
        val librarySession = session ?: return
        val state = source.state()
        carFolderIds(state).forEach { id ->
            val count = (carAllChildren(parseCarId(id), state) as? CarOutcome.Ok)?.value?.size ?: 0
            runCatching { librarySession.notifyChildrenChanged(id, count, null) }
        }
    }

    // ---- Answers ----

    private fun <T : Any> denied(): ListenableFuture<LibraryResult<T>> =
        Futures.immediateFuture(LibraryResult.ofError<T>(SessionError(SessionError.ERROR_PERMISSION_DENIED, "Not allowed")))

    private fun errorCode(kind: CarFailure) = when (kind) {
        CarFailure.SETUP_REQUIRED -> SessionError.ERROR_SESSION_SETUP_REQUIRED
        CarFailure.BAD_VALUE -> SessionError.ERROR_BAD_VALUE
        CarFailure.UNAVAILABLE -> SessionError.ERROR_IO
        CarFailure.NOT_ALLOWED -> SessionError.ERROR_SESSION_PARENTAL_CONTROL_RESTRICTED
    }

    private fun <T : Any> CarOutcome.Fail.toResult(): LibraryResult<T> = LibraryResult.ofError<T>(SessionError(errorCode(kind), message))

    /** Runs [block] on the main thread; whatever goes wrong becomes an error result, never a crash. */
    private fun <T : Any> libraryFuture(block: suspend () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> {
        val future = SettableFuture.create<LibraryResult<T>>()
        scope.launch {
            try {
                future.set(block())
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (e: Throwable) {
                future.set(LibraryResult.ofError<T>(SessionError(SessionError.ERROR_UNKNOWN, CAR_BAD_REQUEST_TEXT)))
            }
        }
        return future
    }

    // ---- Items ----

    private fun rootItem(id: String): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle("Lantern")
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .build(),
        )
        .build()

    private fun CarNode.toItem(): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIsBrowsable(folder)
            .setIsPlayable(!folder)
            .setMediaType(if (folder) MediaMetadata.MEDIA_TYPE_FOLDER_AUDIO_BOOKS else MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
        if (!folder) meta.setArtist(subtitle)
        slug?.let { s -> coverUriFor(context, s)?.let { meta.setArtworkUri(it) } }
        completion?.let { c ->
            meta.setExtras(
                Bundle().apply {
                    putInt(
                        MediaConstants.EXTRAS_KEY_COMPLETION_STATUS,
                        when (c.status) {
                            CarProgress.NOT_PLAYED -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
                            CarProgress.PARTIAL -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                            CarProgress.FULL -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                        },
                    )
                    if (c.status == CarProgress.PARTIAL) putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, c.percent / 100.0)
                },
            )
        }
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta.build()).build()
    }

    /**
     * The last check before an item goes to a controller: no playable address, and no picture address except our own
     * cover address. A controller other than this app also gets read permission on that one cover.
     */
    private fun safe(controller: MediaSession.ControllerInfo, item: MediaItem): MediaItem {
        var out = item
        if (out.localConfiguration != null) out = out.buildUpon().setUri(null as Uri?).setMimeType(null).build()
        val art = out.mediaMetadata.artworkUri
        if (!isCarSafeArtwork(art?.toString(), authority) || out.mediaMetadata.artworkData != null) {
            out = out.buildUpon()
                .setMediaMetadata(out.mediaMetadata.buildUpon().setArtworkUri(null).setArtworkData(null, null).build())
                .build()
        } else if (art != null && !isSelf(controller)) {
            CoverGrants.grant(context, controller.packageName, art)
        }
        return out
    }

    private fun items(controller: MediaSession.ControllerInfo, nodes: List<CarNode>): ImmutableList<MediaItem> =
        ImmutableList.copyOf(nodes.map { safe(controller, it.toItem()) })

    // ---- Browsing ----

    fun onGetLibraryRoot(controller: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
        if (!allowed(controller)) return denied()
        val recent = params?.isRecent == true
        // How the car draws the tabs and the books. Nothing the car sent is passed back.
        val extras = Bundle().apply {
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_LIST_ITEM)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        }
        val rootParams = LibraryParams.Builder().setRecent(recent).setExtras(extras).build()
        return Futures.immediateFuture(LibraryResult.ofItem(rootItem(if (recent) CAR_RECENT_ID else CAR_ROOT_ID), rootParams))
    }

    fun onGetItem(controller: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
        if (!allowed(controller)) return denied()
        return libraryFuture {
            when (val r = carItem(parseCarId(mediaId), source.state())) {
                is CarOutcome.Fail -> r.toResult()
                is CarOutcome.Ok -> LibraryResult.ofItem(safe(controller, r.value.toItem()), null)
            }
        }
    }

    fun onGetChildren(
        controller: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (!allowed(controller)) return denied()
        return libraryFuture {
            when (val r = carChildren(parseCarId(parentId), source.state(), page, pageSize)) {
                is CarOutcome.Fail -> r.toResult()
                is CarOutcome.Ok -> LibraryResult.ofItemList(items(controller, r.value), null)
            }
        }
    }

    fun onSubscribe(controller: MediaSession.ControllerInfo, parentId: String): ListenableFuture<LibraryResult<Void>> {
        if (!allowed(controller)) return denied()
        return libraryFuture {
            when (val r = carAllChildren(parseCarId(parentId), source.state())) {
                is CarOutcome.Fail -> r.toResult()
                is CarOutcome.Ok -> LibraryResult.ofVoid()
            }
        }
    }

    fun onUnsubscribe(controller: MediaSession.ControllerInfo): ListenableFuture<LibraryResult<Void>> =
        if (!allowed(controller)) denied() else Futures.immediateFuture(LibraryResult.ofVoid())

    // ---- Search ----

    private fun searchBooks(state: CarState, query: String): CarOutcome<List<CarNode>> {
        carStateFailure(state)?.let { return it }
        state as CarState.Ready
        return CarOutcome.Ok(carSearch(carVisibleCards(state.view, state.cards), query).map(::carBookNode))
    }

    fun onSearch(
        session: MediaLibrarySession,
        controller: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
        if (!allowed(controller)) return denied()
        val clean = cleanCarQuery(query)?.takeIf { it.isNotEmpty() }
            ?: return Futures.immediateFuture(LibraryResult.ofError<Void>(SessionError(SessionError.ERROR_BAD_VALUE, CAR_BAD_REQUEST_TEXT)))
        return libraryFuture {
            when (val r = searchBooks(source.state(), clean)) {
                is CarOutcome.Fail -> r.toResult()
                is CarOutcome.Ok -> {
                    session.notifySearchResultChanged(controller, query, r.value.size, null)
                    LibraryResult.ofVoid()
                }
            }
        }
    }

    fun onGetSearchResult(
        controller: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        if (!allowed(controller)) return denied()
        val clean = cleanCarQuery(query)?.takeIf { it.isNotEmpty() }
            ?: return Futures.immediateFuture(LibraryResult.ofError<ImmutableList<MediaItem>>(SessionError(SessionError.ERROR_BAD_VALUE, CAR_BAD_REQUEST_TEXT)))
        return libraryFuture {
            when (val r = searchBooks(source.state(), clean)) {
                is CarOutcome.Fail -> r.toResult()
                is CarOutcome.Ok -> carPageOf(r.value, page, pageSize)
                    ?.let { LibraryResult.ofItemList(items(controller, it), null) }
                    ?: LibraryResult.ofError(SessionError(SessionError.ERROR_BAD_VALUE, CAR_BAD_REQUEST_TEXT))
            }
        }
    }

    // ---- Playing ----

    private fun refuse(
        session: MediaSession,
        controller: MediaSession.ControllerInfo?,
        kind: CarFailure,
        message: String,
    ): Nothing {
        val error = SessionError(errorCode(kind), message)
        // The car shows the sentence; the failed request ends the start.
        if (controller != null) session.sendError(controller, error) else session.sendError(error)
        throw IllegalStateException(message)
    }

    /**
     * What a start from a car or the system comes to: our queue for the one book it named (by our ID or by search
     * text), from where the person left off, after the same checks as every other way of starting a book. Nothing
     * the request carries but the ID or search text is used. [target] says where the book comes from.
     */
    private suspend fun queueFor(
        session: MediaSession,
        controller: MediaSession.ControllerInfo?,
        request: (visible: List<LanternCard>) -> CarPlayTarget,
    ): MediaSession.MediaItemsWithStartPosition {
        val state = source.state()
        carStateFailure(state)?.let { refuse(session, controller, it.kind, it.message) }
        state as CarState.Ready
        val visible = carVisibleCards(state.view, state.cards)
        val slug = when (val target = request(visible)) {
            is CarPlayTarget.Book -> target.slug
            CarPlayTarget.ResumeLast -> carLastBook(visible)?.slug
            CarPlayTarget.NotFound -> null
        } ?: refuse(session, controller, CarFailure.BAD_VALUE, CAR_NOT_FOUND_TEXT)
        return when (val decision = PlaybackLauncher.decide(context, slug)) {
            is LaunchDecision.Stop -> {
                val (kind, text) = carLaunchFailure(decision.result) ?: (CarFailure.UNAVAILABLE to CAR_BAD_REQUEST_TEXT)
                refuse(session, controller, kind, text)
            }
            is LaunchDecision.Go -> startQueue(session, controller, decision)
        }
    }

    private fun startQueue(
        session: MediaSession,
        controller: MediaSession.ControllerInfo?,
        go: LaunchDecision.Go,
    ): MediaSession.MediaItemsWithStartPosition {
        val api = LanternApi.shared(context)
        // The reporter needs the card's details to count the listening, as for every other way of starting.
        PlaybackRegistry.note(api.signedInUserId, go.card)
        val cover = coverUriFor(context, go.card.slug)
        if (cover != null && controller != null && !isSelf(controller)) CoverGrants.grant(context, controller.packageName, cover)
        // Stories books keep their chosen speed, as when started from the phone. Not while a cast device plays.
        if (cast?.casting() != true) session.player.setPlaybackSpeed(api.speedFor(go.card))
        // A book started from the car never repeats, whatever the one before did.
        session.player.repeatMode = repeatModeOf(false)
        return MediaSession.MediaItemsWithStartPosition(lanternMediaItems(go.card, cover), go.trackIdx, go.posMs)
    }

    /** Wraps [queueFor] as a future; while casting, the result is swapped for the device's links as for any start. */
    private fun startFuture(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        request: (List<LanternCard>) -> CarPlayTarget,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        scope.launch {
            try {
                future.set(queueFor(session, controller, request))
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (e: Throwable) {
                future.setException(e)
            }
        }
        val casting = cast?.takeIf { it.casting() } ?: return future
        return Futures.transformAsync(future, { r -> casting.resolve(r.mediaItems, r.startIndex, r.startPositionMs) }, MoreExecutors.directExecutor())
    }

    /** A start request from outside this app. Only the first item is read, and only its ID and search text. */
    fun onSetMediaItemsFromOutside(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        if (!allowed(controller)) return Futures.immediateFailedFuture(SecurityException("Not allowed"))
        // An empty request clears nothing and starts nothing.
        if (mediaItems.isEmpty()) return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET))
        val asked = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.first()
        val id = asked.mediaId.takeIf { it != MediaItem.DEFAULT_MEDIA_ID }
        val query = asked.requestMetadata.searchQuery
        return startFuture(session, controller) { visible -> carPlayTarget(id, query, visible) }
    }

    fun onAddMediaItemsFromOutside(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<List<MediaItem>> {
        if (mediaItems.isEmpty()) return Futures.immediateFuture(emptyList())
        val started = onSetMediaItemsFromOutside(session, controller, mediaItems, 0)
        return Futures.transform(started, { it.mediaItems }, MoreExecutors.directExecutor())
    }

    /** Headset or car "play" with the app closed: the last book of the signed-in person, after the usual checks. */
    fun onPlaybackResumption(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        if (!allowed(controller)) return Futures.immediateFailedFuture(SecurityException("Not allowed"))
        // Resuming never moves a book onto a cast device by itself.
        if (cast?.casting() == true) return Futures.immediateFailedFuture(UnsupportedOperationException("Not while casting"))
        return startFuture(session, controller) { CarPlayTarget.ResumeLast }
    }
}
