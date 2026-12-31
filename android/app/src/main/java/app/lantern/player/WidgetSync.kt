package app.lantern.player

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.glance.appwidget.updateAll
import androidx.media3.common.Player
import coil.imageLoader
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale
import coil.size.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream

/** The longest side of the cover kept for the widget. Far under what a home screen widget may carry. */
private const val WIDGET_COVER_PX = 256

/**
 * Keeps the home screen widget current. Nothing here runs on a timer of its own: the playback service reports what the
 * player does ([attach]), a progress refresh is scheduled only while a book plays (at most once a minute, see
 * [widgetShouldPush]), and nothing is scheduled while nothing plays. The widget is also cleared, at once, when the
 * person signed in, the server or the "Who's listening?" choice changes. All of this is skipped when there is no
 * widget on a home screen.
 */
object WidgetSync {
    private val WATCHED_KEYS = setOf("user_id", "auth_token", "offline_person", "family_token", "server_url")

    private lateinit var app: Context
    private lateinit var store: WidgetStore
    private var started = false
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    @Volatile private var player: Player? = null
    @Volatile private var lastPush: WidgetPush? = null
    @Volatile private var lastLibraryAt = 0L
    @Volatile private var identity = ""
    private var ticker: Job? = null

    // Held here: the preferences keep only a weak reference to a listener.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in WATCHED_KEYS) check()
    }

    /** Call once from the application. A television has no widget, so nothing starts there. */
    @Synchronized
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        if (isTelevisionUi(app)) return
        started = true
        store = WidgetStore.get(app)
        app.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefsListener)
        ProfileChoice.listen { check() }
        // A new process has not seen "Who's listening?" answered: a widget left on screen from the last one must not
        // keep a person's book. This clears it before anything else draws.
        identity = currentIdentity()
        if (!CarSource.shared(app).accessOpen()) store.clear()
        if (hasWidgets()) refresh()
    }

    private fun currentIdentity(): String {
        val api = LanternApi.shared(app)
        return listOf(api.signedInUserId.orEmpty(), api.serverUrl, CarSource.shared(app).accessOpen().toString()).joinToString("|")
    }

    /**
     * Clears the widget now when the person, the server or the picker choice is not what it was. Safe to call at any
     * time and from any thread; a call that finds nothing changed does nothing.
     */
    fun check() {
        if (!started) return
        val now = currentIdentity()
        if (now == identity) return
        identity = now
        store.clear()
        lastPush = null
        if (hasWidgets()) {
            scope.launch { runCatching { redraw() } }
            refresh()
        }
    }

    fun hasWidgets(): Boolean = runCatching {
        AppWidgetManager.getInstance(app).getAppWidgetIds(ComponentName(app, LanternWidgetReceiver::class.java)).isNotEmpty()
    }.getOrDefault(false)

    /** What the widget draws right now: the stored state under the live sign-in and picker rules. */
    fun currentView(context: Context): WidgetView {
        val api = LanternApi.shared(context)
        val accessOpen = CarSource.shared(context).accessOpen()
        val stored = if (started) store.read() else WidgetStore.get(context).read()
        return widgetView(accessOpen, api.signedInUserId, stored, System.currentTimeMillis())
    }

    /** What the widget is showing. [Choose][WidgetView.Choose] until the first [reload]. */
    class Drawing(val view: WidgetView, val cover: Bitmap?)

    private val _drawing = MutableStateFlow(Drawing(WidgetView.Choose, null))
    val drawing: StateFlow<Drawing> = _drawing
    private val drawingLock = Mutex()

    /** Reads what to show now. One at a time, so an older read never replaces a newer one. */
    suspend fun reload(context: Context) = drawingLock.withLock {
        val view = currentView(context)
        val cover = (view as? WidgetView.Book)
            ?.let { WidgetStore.get(context).coverFile(it.book.cover) }
            ?.let { file -> runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull() }
        _drawing.value = Drawing(view, cover)
    }

    /** Reads again and draws: a running drawing session follows [drawing], and a stopped one is started. */
    private suspend fun redraw() {
        reload(app)
        LanternWidget().updateAll(app)
    }

    // ---- The player ----

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (!events.containsAny(
                    Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_TIMELINE_CHANGED,
                )
            ) return
            followPlaying(isPlaying(player))
            refresh()
        }
    }

    private fun isPlaying(p: Player) =
        p.playWhenReady && (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING)

    /** Main thread. The service's player (the cast while casting) for as long as the service lives. */
    fun attach(sessionPlayer: Player) {
        if (!started) return
        player = sessionPlayer
        sessionPlayer.addListener(playerListener)
        refresh()
    }

    fun detach(sessionPlayer: Player) {
        if (!started) return
        sessionPlayer.removeListener(playerListener)
        if (player === sessionPlayer) player = null
        followPlaying(false)
        refresh()
    }

    /** A refresh every minute, only while a book plays; nothing is scheduled otherwise. */
    private fun followPlaying(playing: Boolean) {
        if (!playing) {
            ticker?.cancel()
            ticker = null
            return
        }
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                delay(WIDGET_PROGRESS_GAP_MS)
                refresh()
            }
        }
    }

    /** The phone loaded the library: the last book may have changed (listening on another device). At most once a minute. */
    fun libraryLoaded(all: Boolean) {
        if (!started || all) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastLibraryAt < WIDGET_PROGRESS_GAP_MS) return
        lastLibraryAt = now
        refresh()
    }

    // ---- Updating ----

    private class Snap(val mediaId: String?, val positionMs: Long, val playing: Boolean)

    /** Redraws the widget from the player and the library, unless nothing but progress changed too soon. */
    fun refresh() {
        if (!started) return
        main.post {
            if (!hasWidgets()) return@post
            val p = player
            val snap = if (p != null && p.mediaItemCount > 0) Snap(p.currentMediaItem?.mediaId, p.currentPosition, isPlaying(p)) else null
            scope.launch { mutex.withLock { runCatching { update(snap) } } }
        }
    }

    private suspend fun update(snap: Snap?) {
        val api = LanternApi.shared(app)
        val source = CarSource.shared(app)
        val uid = api.signedInUserId
        if (uid == null || !source.accessOpen()) {
            store.clear()
            lastPush = null
            redraw()
            return
        }
        val ref = parseMediaRef(snap?.mediaId)
        val nowCard = if (snap != null && ref != null) PlaybackRegistry.find(uid, ref.slug) else null
        val card: LanternCard?
        var book: WidgetBook?
        if (nowCard != null && snap != null && ref != null) {
            card = nowCard
            book = bookOf(nowCard, ref.track, snap.positionMs / 1000.0, snap.playing)
        } else {
            when (val state = source.state()) {
                CarState.NeedsChoice -> {
                    store.clear()
                    lastPush = null
                    redraw()
                    return
                }
                // Nothing new is known: leave what is shown.
                is CarState.Failed -> return
                is CarState.Ready -> {
                    card = widgetLastCard(carVisibleCards(state.view, state.cards))
                    book = card?.let { bookOf(it, null, 0.0, false) }
                }
            }
        }
        if (api.signedInUserId != uid) return
        val url = card?.displayCoverUrl()
        book = book?.copy(cover = url?.let { WidgetStore.coverName(book!!.slug, it) })
        val now = SystemClock.elapsedRealtime()
        if (!widgetShouldPush(lastPush, widgetKey(uid, book), now, book?.playing == true)) return

        var bytes: ByteArray? = null
        if (book?.cover != null && store.coverFile(book.cover) == null) {
            bytes = url?.let { loadCover(it) }
            if (bytes == null) book = book.copy(cover = null)
        }
        val prior = store.read()?.takeIf { it.personId == uid }
        // A new start clears an old refusal; a refusal stays while nothing plays.
        val message = prior?.message?.takeIf { book?.playing != true }
        val written = store.commit(WidgetStored(uid, book, message, prior?.messageAt ?: 0L), bytes) {
            api.signedInUserId == uid && source.accessOpen()
        }
        if (written) {
            lastPush = WidgetPush(widgetKey(uid, book), now)
            redraw()
        }
    }

    private fun bookOf(card: LanternCard, trackNum: Int?, positionSec: Double, playing: Boolean): WidgetBook {
        val idx = card.tracks.indexOfFirst { it.num == trackNum }
        val fraction = if (idx >= 0) widgetFraction(card.tracks.map { it.duration }, idx, positionSec) else widgetFractionOf(card)
        return WidgetBook(
            slug = card.slug,
            title = card.title.trim().take(120),
            subtitle = widgetSubtitle(card.author, card.tracks.getOrNull(idx)?.title, card.tracks.size),
            fraction = fraction,
            playing = playing,
            cover = null,
        )
    }

    /** A refusal from a tap on the widget, shown in it for a short while. Null clears it. */
    fun showMessage(personId: String?, text: String?) {
        if (!started) return
        val api = LanternApi.shared(app)
        val source = CarSource.shared(app)
        // Nothing is said about a book to nobody: with no one signed in, the widget only asks to choose.
        if (personId == null) return
        store.setMessage(text, System.currentTimeMillis()) { api.signedInUserId == personId && source.accessOpen() }
        scope.launch { runCatching { redraw() } }
    }

    private suspend fun loadCover(url: String): ByteArray? {
        val request = ImageRequest.Builder(app)
            .data(url)
            .size(Size(WIDGET_COVER_PX, WIDGET_COVER_PX))
            .scale(Scale.FIT)
            .precision(Precision.INEXACT)
            .allowHardware(false)
            .build()
        val bitmap = (app.imageLoader.execute(request).drawable as? BitmapDrawable)?.bitmap ?: return null
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest <= WIDGET_COVER_PX) bitmap else {
            val factor = WIDGET_COVER_PX.toFloat() / longest
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * factor).toInt().coerceAtLeast(1), (bitmap.height * factor).toInt().coerceAtLeast(1), true)
        }
        return ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }
}
