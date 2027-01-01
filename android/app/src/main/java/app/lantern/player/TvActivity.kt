package app.lantern.player

import android.content.ComponentName
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import android.widget.Toast
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.compose.AsyncImage
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val SEEK_LONG_MS = 30_000L
private const val SEEK_SHORT_MS = 10_000L

private fun MediaController.seekBy(deltaMs: Long) {
    val end = duration.takeIf { it > 0 } ?: Long.MAX_VALUE
    seekTo((currentPosition + deltaMs).coerceIn(0L, end))
}

class TvActivity : FragmentActivity() {
    private lateinit var api: LanternApi
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var lastInteractionMs by mutableLongStateOf(System.currentTimeMillis())

    /** Set by the app while the black burn-in screen is up. */
    @Volatile private var screensaverShowing = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val wasAsleep = screensaverShowing
        lastInteractionMs = System.currentTimeMillis()
        // Remote media keys work from any screen.
        val mc = controllerFuture?.takeIf { it.isDone }?.let { runCatching { it.get() }.getOrNull() }
        if (mc != null && mc.mediaItemCount > 0) {
            val handled = when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (event.action == KeyEvent.ACTION_DOWN) { if (mc.isPlaying) mc.pause() else mc.play() }; true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { if (event.action == KeyEvent.ACTION_DOWN) mc.play(); true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (event.action == KeyEvent.ACTION_DOWN) mc.pause(); true }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (event.action == KeyEvent.ACTION_DOWN) mc.seekToNextMediaItem(); true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (event.action == KeyEvent.ACTION_DOWN) mc.seekToPreviousMediaItem(); true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (event.action == KeyEvent.ACTION_DOWN) mc.seekBy(SEEK_LONG_MS); true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { if (event.action == KeyEvent.ACTION_DOWN) mc.seekBy(-SEEK_LONG_MS); true }
                else -> false
            }
            if (handled) return true
        }
        // The first press only wakes the screen; it must not also click whatever is underneath.
        if (wasAsleep) {
            screensaverShowing = false
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        api = LanternApi(this)

        setContent {
            var themeMode by remember { mutableStateOf(api.themeMode) }
            val palette = lanternPaletteFor(themeMode)

            val downloadScope = rememberCoroutineScope()
            val downloads = remember {
                DownloadActions(
                    Offline.get(applicationContext), api, downloadScope,
                    askNotifications = { requestNotificationPermissionOnce(this) },
                ) {
                    Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show()
                }
            }
            MaterialTheme(colorScheme = palette.colorScheme, typography = lanternTypography()) {
              CompositionLocalProvider(LocalDownloads provides downloads) {
                LanternTvApp(
                    api = api,
                    palette = palette,
                    themeMode = themeMode,
                    lastInteractionMs = lastInteractionMs,
                    onScreensaver = { screensaverShowing = it },
                    onCycleTheme = {
                        val next = AppThemeMode.entries[(themeMode.ordinal + 1) % AppThemeMode.entries.size]
                        themeMode = next
                        api.themeMode = next
                    },
                    onInitController = { onReady ->
                        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
                        val future = MediaController.Builder(this, token).buildAsync()
                        controllerFuture = future
                        future.addListener({
                            runCatching { future.get() }.onSuccess(onReady)
                        }, ContextCompat.getMainExecutor(this))
                    }
                )
              }
            }
        }
    }

    // Home button, app switching or TV off: don't keep playing in the background.
    override fun onStop() {
        if (!isChangingConfigurations) controllerFuture?.takeIf { it.isDone }?.let { runCatching { it.get().pause() } }
        super.onStop()
    }

    override fun onDestroy() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        // Closing the app ends the choice: the next launch asks "Who's listening?" again, and so does the car.
        if (isFinishing) ProfileChoice.set(false)
        super.onDestroy()
    }
}

@Composable
fun LanternTvApp(
    api: LanternApi,
    palette: LanternPalette,
    themeMode: AppThemeMode,
    lastInteractionMs: Long,
    onScreensaver: (Boolean) -> Unit,
    onCycleTheme: () -> Unit,
    onInitController: ((MediaController) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf(api.savedUser) }
    var cards by remember { mutableStateOf<List<LanternCard>>(emptyList()) }
    var selectedCard by remember { mutableStateOf<LanternCard?>(null) }
    // The book last opened, so Back lands on its card again instead of the first one.
    var lastOpenedSlug by remember { mutableStateOf<String?>(null) }
    var playingCard by remember { mutableStateOf<LanternCard?>(null) }
    var currentTrackIdx by remember { mutableIntStateOf(0) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var guardSec by remember { mutableIntStateOf(api.screenGuardSec) }
    var showSettings by remember { mutableStateOf(false) }
    // Set when an adult chooses a password over the profile picker on this launch.
    var usePassword by remember { mutableStateOf(false) }
    // The picker shows on every launch of a home device; this is set once a profile (or password) got us in.
    var profileChosen by rememberSaveable { mutableStateOf(false) }
    // The playback service (the car) has no screen: it learns here whether a person was chosen on this launch.
    LaunchedEffect(profileChosen) { ProfileChoice.set(profileChosen) }
    // "Switch profile" returns to the picker without opening the saved profile again until the next launch.
    var autoSuppressed by rememberSaveable { mutableStateOf(false) }
    // Households to choose from after a password sign-in (an adult in several).
    var chooseFrom by remember { mutableStateOf<List<HouseholdInfo>?>(null) }
    var chooseError by remember { mutableStateOf("") }
    var me by remember { mutableStateOf<MeInfo?>(null) }
    var meVersion by remember { mutableIntStateOf(0) }
    var recapStatus by remember { mutableStateOf<RecapStatus?>(null) }
    var showRecap by remember { mutableStateOf(false) }
    var oledScreensaverActive by remember { mutableStateOf(false) }
    var shiftIndex by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var language by remember { mutableStateOf("all") }
    var selectedAge by remember { mutableStateOf("all") }
    var searching by remember { mutableStateOf(false) }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    // Set while quiet hours or the daily limit apply to this account; shows the rest screen.
    var rest by remember { mutableStateOf<Rest?>(null) }
    var storyLoading by remember { mutableStateOf(false) }
    var storyFailed by remember { mutableStateOf(false) }
    // A child's refused book ("Locked to one audiobook", "Not on your shelf"), in friendly words.
    var childNotice by remember { mutableStateOf<String?>(null) }
    // More books: parent PIN (D-pad pad), then the whole library with "Add to shelf".
    var showMoreBooks by remember { mutableStateOf(false) }
    // Set when the server stops accepting the saved sign-in; handled once signOutNow exists below.
    var sessionExpired by remember { mutableStateOf(false) }
    // The book the player holds, as the player reports it. A book started elsewhere (a widget, a car, a tag)
    // shows up here and is picked up below.
    var playerSlug by remember { mutableStateOf<String?>(null) }
    // Downloads, the stored offline rules and listening waiting to sync for whoever is signed in.
    val offlineStore = remember { Offline.get(api.appContext) }
    LaunchedEffect(user) {
        val u = user
        // Reads the stored downloads and rules from disk, so off the main thread.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { offlineStore.bind(u?.id, u?.role != "kid") }
        if (u != null) {
            OfflineSync.run(api)
            offlineStore.refresh()
        }
    }

    LaunchedEffect(Unit) {
        onInitController { mc ->
            controller = mc
            mc.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    currentTrackIdx = mc.currentMediaItemIndex.coerceAtLeast(0)
                    playerSlug = slugOfMediaId(mediaItem?.mediaId)
                }
            })
            playerSlug = slugOfMediaId(mc.currentMediaItem?.mediaId)
            mc.addListener(
                playbackProblemListener(
                    onLoading = { storyLoading = it },
                    onHealthy = { storyFailed = false },
                    onError = { e ->
                        // A refused stream (403 "rest") shows the rest screen; anything else is a load error.
                        scope.launch {
                            val resting = restFromPlaybackError(e) ?: api.fetchRest(fresh = true).getOrNull()
                            if (resting != null) {
                                rest = resting
                                mc.pause()
                            } else {
                                // A child's rules may have changed: ask the server before calling it a load error.
                                val failed = playingCard?.slug
                                val freshResult = api.fetchMe(fresh = true)
                                val libResult = api.fetchLibrary()
                                if (freshResult.exceptionOrNull() is SessionExpired || libResult.exceptionOrNull() is SessionExpired) {
                                    sessionExpired = true
                                    return@launch
                                }
                                val fresh = freshResult.getOrNull()
                                val lib = libResult.getOrNull()
                                if (fresh != null) me = fresh
                                if (lib != null) cards = lib
                                val note = refusalAfterFailure(failed, fresh?.childRules, lib.orEmpty().map { it.slug }.toSet())
                                if (note != null) {
                                    childNotice = note
                                    mc.run { stop(); clearMediaItems() }
                                    playingCard = null
                                    selectedCard = null
                                } else {
                                    storyFailed = true
                                }
                            }
                        }
                    },
                )
            )
        }
    }

    // The player service may be playing a book this screen did not start: after the screen is rebuilt, or when a
    // widget, car or tag started it. Pick that book up without touching the player.
    LaunchedEffect(controller, cards, playerSlug) {
        val mc = controller ?: return@LaunchedEffect
        val slug = playerSlug ?: return@LaunchedEffect
        if (playingCard?.slug == slug || rest != null || mc.mediaItemCount == 0) return@LaunchedEffect
        val card = cards.firstOrNull { it.slug == slug } ?: PlaybackRegistry.find(user?.id, slug) ?: return@LaunchedEffect
        playingCard = card
        currentTrackIdx = mc.currentMediaItemIndex.coerceAtLeast(0)
        isPlaying = mc.isPlaying
    }

    // The service stops playback when the account rests; show the rest screen right away.
    LaunchedEffect(Unit) {
        PlaybackRestSignal.events.collect { rest = it }
    }

    // Notification, lock-screen and headset buttons can start playback too: while resting, stop it and drop
    // the queue so nothing plays from the buffer. The saved resume position stays on the server.
    LaunchedEffect(rest, isPlaying) {
        if (rest != null) {
            controller?.run { pause(); stop(); clearMediaItems() }
            playingCard = null
        }
    }

    // While something plays, look again every minute so a kid stops soon after quiet hours start.
    WhileOpen(user, isPlaying, everyMs = 60_000L) {
        if (user != null && isPlaying) api.fetchRest().onSuccess { rest = it }
    }

    // Also reloads on returning to the home screen so "Continue listening" is current.
    WhileOpen(user, selectedCard == null, everyMs = LIBRARY_REFRESH_MS) {
        if (user != null && selectedCard == null) {
            api.fetchLibrary().onSuccess {
                cards = it
                // Back online: send what was listened offline and refresh the downloads' rules.
                if (!ConnectionState.offline) OfflineSync.run(api)
            }
        }
    }

    // Quiet hours and the daily limit start and end while the app is open, so check on every refresh.
    WhileOpen(user, everyMs = LIBRARY_REFRESH_MS) {
        if (user != null) api.fetchRest().onSuccess { rest = it }
    }

    // Lantern Recap: checked on start, on every return to the app and twice an hour.
    WhileOpen(user, everyMs = 30 * 60_000L) {
        recapStatus = if (user != null) api.recapStatus().getOrNull() else null
    }

    // Position polling + OLED Burn-In Screensaver timer. Listening reports and offline recording run in the playback service.
    LaunchedEffect(controller, playingCard, isPlaying, guardSec, lastInteractionMs) {
        var tick = 0
        while (true) {
            val mc = controller
            val card = playingCard
            if (mc != null && card != null) {
                positionMs = mc.currentPosition.coerceAtLeast(0L)
                durationMs = mc.duration.takeIf { it > 0 }
                    ?: ((card.tracks.getOrNull(currentTrackIdx)?.duration ?: 0.0) * 1000).toLong()
            }

            val idleSec = (System.currentTimeMillis() - lastInteractionMs) / 1000L
            oledScreensaverActive = guardSec > 0 && isPlaying && idleSec >= guardSec
            onScreensaver(oledScreensaverActive && playingCard != null)
            if (oledScreensaverActive && tick % 15 == 0) {
                shiftIndex = (shiftIndex + 1) % 6
            }
            tick++
            delay(1000)
        }
    }

    fun playCard(card: LanternCard, startTrackIdx: Int, startPosMs: Long = 0L) {
        val mc = controller ?: return
        playingCard = card
        playerSlug = card.slug
        currentTrackIdx = startTrackIdx
        storyFailed = false
        mc.playLanternCard(api, card, startTrackIdx, startPosMs)
    }

    fun resumeCard(card: LanternCard) {
        val (idx, posMs) = card.resumePoint()
        playCard(card, idx, posMs)
    }

    // Prepare again at the same book, track and position; if the player lost its items, start the book over.
    fun retryPlayback() {
        val mc = controller ?: return
        storyFailed = false
        if (mc.mediaItemCount > 0) {
            mc.prepare()
            mc.play()
        } else {
            playingCard?.let { resumeCard(it) }
        }
    }

    // Drops everything the last profile or household had open.
    fun clearSessionState() {
        controller?.run { stop(); clearMediaItems() }
        playingCard = null
        selectedCard = null
        cards = emptyList()
        searching = false
        searchQuery = ""
        language = "all"
        selectedAge = "all"
        showSettings = false
        showMoreBooks = false
        childNotice = null
        rest = null
        storyFailed = false
        SleepTimer.set(SleepTimer.OFF)
        me = null
    }

    // The device token stays, so the picker comes back. [suppressAuto] keeps the saved profile from opening again.
    fun signOutNow(suppressAuto: Boolean = false) {
        clearSessionState()
        api.logout()
        user = null
        usePassword = false
        profileChosen = false
        if (suppressAuto) autoSuppressed = true
    }

    fun signedIn(result: SignInResult) {
        when (result) {
            is SignInResult.SignedIn -> { user = result.user; profileChosen = true }
            is SignInResult.ChooseHousehold -> { chooseError = ""; chooseFrom = result.households }
        }
    }

    // Settings: move this account to another of its households.
    suspend fun switchHousehold(h: HouseholdInfo): String? {
        var message: String? = null
        api.chooseHousehold(h.id, "TV")
            .onSuccess {
                clearSessionState()
                user = it
                meVersion++
            }
            .onFailure { message = friendlyError(it, "Couldn't switch family") }
        return message
    }

    LaunchedEffect(user, meVersion) {
        if (user != null) {
            api.fetchMe()
                .onSuccess {
                    me = it
                    api.savedUser?.let { saved -> if (saved != user) user = saved }
                }
                .onFailure { if (it is SessionExpired) signOutNow() }
        }
    }

    LaunchedEffect(sessionExpired) {
        if (sessionExpired) {
            sessionExpired = false
            signOutNow()
        }
    }

    // A child's rules (story lock, curated shelf) can change while the TV sleeps: look again on every return
    // and every few minutes, and reload the library when they did.
    WhileOpen(user, everyMs = LIBRARY_REFRESH_MS) {
        if (user != null && user?.role == "kid") {
            api.fetchMe()
                .onSuccess { fresh ->
                    val changed = rulesChanged(me, fresh)
                    me = fresh
                    // A browse unlock left over from a closed More books must not keep the whole library open.
                    if (shouldEndStaleUnlock(fresh.parentUnlocked, showMoreBooks, childView(user?.role, fresh.childRules))) {
                        api.endUnlock()
                        api.fetchLibrary().onSuccess { cards = it }
                    } else if (changed) {
                        api.fetchLibrary().onSuccess { cards = it }
                    }
                }
                .onFailure { if (it is SessionExpired) signOutNow() }
        }
    }

    // Done, Back or five quiet minutes: hide the other books again and reload the child's own shelf.
    fun closeMoreBooks() {
        if (!showMoreBooks) return
        showMoreBooks = false
        scope.launch {
            api.endUnlock()
            api.fetchLibrary().onSuccess { cards = it }
            api.fetchMe().onSuccess { me = it }
        }
    }

    // A child on the TV never sees the update offer, as on the phone.
    UpdatePrompt(enabled = user == null || user?.role != "kid")

    chooseFrom?.let { households ->
        HouseholdChooser(
            palette = palette,
            tv = true,
            households = households,
            error = chooseError,
            onPick = { h ->
                chooseError = ""
                scope.launch {
                    api.chooseHousehold(h.id, "TV")
                        .onSuccess { chooseFrom = null; user = it; profileChosen = true }
                        .onFailure { chooseError = friendlyError(it, "Couldn't switch family") }
                }
            },
            onCancel = { api.cancelPendingSignIn(); chooseFrom = null },
        )
        return
    }
    // A home device asks who is listening on every launch, even with a saved session.
    if (api.familyToken != null && !usePassword && !profileChosen) {
        WhoPicker(
            api = api,
            palette = palette,
            tv = true,
            autoSuppressed = autoSuppressed,
            onPicked = {
                // Never show the last person's library to the next one, even when theirs cannot be loaded.
                if (it.id != user?.id) cards = emptyList()
                user = it
                profileChosen = true
            },
            onUsePassword = {
                signOutNow(suppressAuto = true)
                usePassword = true
            },
        )
        return
    }
    if (user == null) {
        TvLoginScreen(api = api, palette = palette, onSignedIn = ::signedIn)
        return
    }

    // The TV's own screensaver would stop the app, and with it playback.
    val view = LocalView.current
    DisposableEffect(isPlaying) {
        view.keepScreenOn = isPlaying
        onDispose { view.keepScreenOn = false }
    }

    rest?.let { resting ->
        RestScreen(
            rest = resting,
            palette = palette,
            onCheck = { api.fetchRest(fresh = true).onSuccess { rest = it } },
            grownUpLabel = "Grown-up? Sign out",
            onGrownUp = { signOutNow() },
            tv = true,
        )
        return
    }

    if (showMoreBooks && user?.role == "kid") {
        MoreBooksFlow(
            api = api,
            palette = palette,
            tv = true,
            onClose = { closeMoreBooks() },
            onSessionExpired = { signOutNow() },
        )
        return
    }

    if (showRecap) {
        TvRecapScreen(api = api, palette = palette, onClose = { showRecap = false })
        return
    }

    // A child's rules decide what the home screen shows: usual rows, the curated shelf, or one locked story.
    val childMode = childView(user?.role, me?.childRules)
    LaunchedEffect(childMode) {
        if (childMode is ChildView.Story) {
            selectedCard = null
            searching = false
            searchQuery = ""
        }
    }

    BackHandler(enabled = showSettings || selectedCard != null || searching) {
        if (showSettings) {
            showSettings = false
        } else if (selectedCard != null) {
            selectedCard = null
        } else {
            searching = false
            searchQuery = ""
        }
    }

    // OLED Burn-In Prevention Screensaver Overlay
    if (oledScreensaverActive && playingCard != null) {
        val offsets = listOf(
            IntOffset(-160, -80),
            IntOffset(140, -60),
            IntOffset(-100, 90),
            IntOffset(160, 70),
            IntOffset(0, -110),
            IntOffset(40, 100),
        )
        val offset = offsets[shiftIndex % offsets.size]
        val trk = playingCard?.tracks?.getOrNull(currentTrackIdx)

        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.offset { offset },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                CoverImage(
                    model = trk?.iconUrl ?: playingCard?.displayCoverUrl(),
                    title = playingCard?.title.orEmpty(),
                    palette = palette,
                    contentDescription = null,
                    filterQuality = FilterQuality.None,
                    alpha = 0.72f,
                    modifier = Modifier.size(96.dp),
                )
                Text(
                    text = playingCard?.title.orEmpty(),
                    color = Color(0xFFB8B4AC),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                )
                trk?.title?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        color = Color(0xFFA09C94),
                        fontSize = 18.sp,
                    )
                }
                Text(
                    text = "${formatMs(positionMs)} / ${formatMs(durationMs)}",
                    color = Color(0xFF8F8B84),
                    fontSize = 16.sp,
                )
            }
        }
        return
    }

    // The top bar's language and age chips. Ages are offered per language, so the two never add up to an empty screen.
    val inLanguage = remember(cards, language) { if (language == "all") cards else cards.filter { language in it.languageCodes() } }
    val ages = remember(inLanguage) { availableAges(inLanguage) }
    val age = if (selectedAge in ages) selectedAge else "all"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .padding(horizontal = 48.dp, vertical = 27.dp),
    ) {
        // TV Top Bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (showSettings) {
                TvActionChip("Back", palette) { showSettings = false }
            } else if (selectedCard != null) {
                TvActionChip("Back", palette) { selectedCard = null }
            }
            if (!showSettings && selectedCard == null) {
                androidx.compose.foundation.Image(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.lantern_logo),
                    contentDescription = null,
                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)),
                )
            }
            Text(
                text = if (showSettings) "Settings" else selectedCard?.title ?: "Lantern",
                color = palette.ink,
                fontSize = if (!showSettings && selectedCard == null) 54.sp else 26.sp,
                fontFamily = if (!showSettings && selectedCard == null) WordmarkFont else null,
                fontWeight = if (!showSettings && selectedCard == null) FontWeight.Normal else FontWeight.ExtraBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!showSettings) {
                if (SleepTimer.choice != SleepTimer.OFF) {
                    Text(
                        text = SleepTimer.status(),
                        color = palette.muted,
                        fontSize = 14.sp,
                    )
                }
                if (selectedCard == null && recapStatus?.show == true && showBrowsing(childMode)) {
                    TvActionChip("✦ Recap", palette, highlighted = true) { showRecap = true }
                }
                if (selectedCard == null && showMoreBooks(childMode)) {
                    TvActionChip("More books", palette) { showMoreBooks = true }
                }
                if (selectedCard == null && childMode == ChildView.Open) {
                    val languages = remember(cards) { listOf("all") + cards.flatMap { it.languageCodes() }.distinct().sorted() }
                    if (languages.size > 2) {
                        TvActionChip(languageLabel(language), palette) {
                            language = languages[(languages.indexOf(language) + 1) % languages.size]
                        }
                    }
                    if (ages.isNotEmpty()) {
                        TvActionChip(ageGroupLabel(age), palette) {
                            // "all" is not in the list: from it the next is the first group, and after the last comes "all".
                            selectedAge = ages.getOrElse(ages.indexOf(age) + 1) { "all" }
                        }
                    }
                    TvActionChip(if (searching) "Close search" else "Search", palette) {
                        searching = !searching
                        searchQuery = ""
                    }
                }
                TvActionChip("Settings", palette) { showSettings = true }
            }
        }

        val activeCard = selectedCard
        if (showSettings) {
            TvSettings(
                kid = !canManageFamily(user?.role),
                homeDevice = remember(user, meVersion, profileChosen) { api.familyToken != null },
                api = api,
                playingCard = playingCard,
                controller = controller,
                palette = palette,
                themeMode = themeMode,
                onCycleTheme = onCycleTheme,
                guardSec = guardSec,
                recapStatus = recapStatus,
                onToggleRecap = {
                    scope.launch {
                        api.setRecapEnabled(!(recapStatus?.enabled ?: true))
                        recapStatus = api.recapStatus().getOrNull()
                    }
                },
                onShowRecap = {
                    scope.launch {
                        api.restoreRecap()
                        recapStatus = api.recapStatus().getOrNull()
                        showSettings = false
                        showRecap = true
                    }
                },
                onCycleGuard = {
                    guardSec = GUARD_CHOICES.after(guardSec)
                    api.screenGuardSec = guardSec
                },
                onRefresh = {
                    api.fetchLibrary().fold(
                        onSuccess = { cards = it; "${it.size} books" },
                        onFailure = { "Couldn't reach the server" },
                    )
                },
                onSignOut = { signOutNow(suppressAuto = true) },
                onSwitchProfile = { signOutNow(suppressAuto = true) },
                me = me,
                onSwitchHousehold = { h -> switchHousehold(h) },
            )
        } else if (activeCard == null && childMode is ChildView.Story) {
            val locked = storyCard(cards, childMode.slug)
            val here = locked != null && playingCard?.slug == locked.slug
            childNotice?.let { note -> ChildNotice(note, palette, tv = true, modifier = Modifier.padding(bottom = 8.dp)) { childNotice = null } }
            StoryLockScreen(
                card = locked,
                loaded = me != null,
                palette = palette,
                tv = true,
                here = here,
                playing = here && isPlaying,
                loading = here && storyLoading && !storyFailed,
                trackIdx = currentTrackIdx,
                progress = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
                modifier = Modifier.weight(1f),
                onTap = { card ->
                    if (playingCard?.slug == card.slug) controller?.let { if (it.isPlaying) it.pause() else it.play() }
                    else resumeCard(card)
                },
            )
        } else if (activeCard == null) {
            val nowPlaying = playingCard
            childNotice?.let { note -> ChildNotice(note, palette, tv = true, modifier = Modifier.padding(bottom = 8.dp)) { childNotice = null } }
            val stripFocus = remember { FocusRequester() }
            if (nowPlaying != null) {
                TvNowPlaying(
                    card = nowPlaying,
                    trackIdx = currentTrackIdx,
                    isPlaying = isPlaying,
                    loading = storyLoading && !storyFailed && !isPlaying,
                    failed = storyFailed,
                    onRetry = { retryPlayback() },
                    palette = palette,
                    playFocus = stripFocus,
                    onPrev = { controller?.seekToPreviousMediaItem() },
                    onToggle = { controller?.let { if (it.isPlaying) it.pause() else it.play() } },
                    onNext = { controller?.seekToNextMediaItem() },
                    onOpen = { lastOpenedSlug = null; selectedCard = nowPlaying },
                )
            }
            val shown = remember(inLanguage, age) { if (age == "all") inLanguage else inLanguage.filter { age in ageGroupsOf(it) } }
            val loadedShelves by api.ageShelves.collectAsState()
            val seed = rememberShuffleSeed()
            val shelves = shelvesFor(loadedShelves, user?.id)
            val isChild = user?.role == "kid"
            TvHome(
                ageRows = remember(shelves, shown, isChild, seed) { if (isChild) emptyList() else ageRows(shelves, shown, seed) },
                picked = remember(shelves, shown, isChild, childMode, seed) {
                    if (isChild) pickedForYou(shelves, user?.id, shown, childMode == ChildView.Shelf, seed) else emptyList()
                },
                preferFocus = if (nowPlaying != null) stripFocus else null,
                cards = shown,
                palette = palette,
                searching = searching,
                query = searchQuery,
                onQuery = { searchQuery = it },
                restoreSlug = lastOpenedSlug,
                curated = childMode == ChildView.Shelf,
                onOpen = { card ->
                    lastOpenedSlug = card.slug
                    selectedCard = card
                    if (api.autoplay && playingCard?.slug != card.slug) resumeCard(card)
                },
            )
        } else {
            val isThisPlaying = playingCard?.slug == activeCard.slug
            val (resumeIdx, resumeMs) = activeCard.resumePoint()
            val trkIdx = if (isThisPlaying) currentTrackIdx else resumeIdx
            val activeTrk = activeCard.tracks.getOrNull(trkIdx)
            val shownMs = if (isThisPlaying) positionMs else resumeMs
            val shownTotalMs = if (isThisPlaying) durationMs else ((activeTrk?.duration ?: 0.0) * 1000).toLong()
            // Land on Play, not on the Back chip, so the remote's first press controls playback.
            val playFocus = remember { FocusRequester() }
            LaunchedEffect(activeCard.slug) { runCatching { playFocus.requestFocus() } }

            // weight, not fillMaxSize: the top bar is already in this Column, so filling the whole
            // screen pushed the list past the bottom edge. Left panel stays put; only the list scrolls.
            Row(modifier = Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                // Left: Cover | Pixel Icon, then Transport
                Column(
                    modifier = Modifier.width(380.dp).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(modifier = Modifier.height(250.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CoverImage(
                            model = activeCard.displayCoverUrl(),
                            title = activeCard.title,
                            palette = palette,
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxHeight().aspectRatio(638f / 1011f).clip(RoundedCornerShape(16.dp)),
                        )
                        Box(
                            modifier = Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(16.dp)).background(palette.pixelBg),
                            contentAlignment = Alignment.Center,
                        ) {
                            CoverImage(
                                model = activeTrk?.iconUrl ?: activeCard.displayCoverUrl(),
                                title = activeCard.title,
                                palette = palette,
                                contentDescription = null,
                                filterQuality = FilterQuality.None,
                                modifier = Modifier.size(180.dp),
                            )
                        }
                    }
                    Text(activeTrk?.title ?: activeCard.title, color = palette.ink, fontSize = 22.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
                    Text("${formatMs(shownMs)} / ${formatMs(shownTotalMs)}", color = palette.muted, fontSize = 18.sp)
                    // Focus the bar, then Left/Right seek 10 s while this book is playing.
                    var barFocused by remember { mutableStateOf(false) }
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { if (shownTotalMs > 0) (shownMs.toFloat() / shownTotalMs).coerceIn(0f, 1f) else 0f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(if (barFocused) 3.dp else 0.dp, if (barFocused) palette.accent else Color.Transparent, RoundedCornerShape(6.dp))
                            .padding(if (barFocused) 6.dp else 0.dp)
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .onFocusChanged { barFocused = it.isFocused }
                            .onPreviewKeyEvent { e ->
                                val mc = controller
                                if (!isThisPlaying || mc == null || e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when (e.key) {
                                    androidx.compose.ui.input.key.Key.DirectionRight -> { mc.seekBy(SEEK_SHORT_MS); true }
                                    androidx.compose.ui.input.key.Key.DirectionLeft -> { mc.seekBy(-SEEK_SHORT_MS); true }
                                    else -> false
                                }
                            }
                            .focusable(),
                        color = palette.accentFill,
                        trackColor = palette.meterTrack,
                    )
                    if (isThisPlaying && storyFailed) {
                        Text(STORY_LOAD_ERROR, color = palette.dangerInk, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (isThisPlaying && storyLoading && !storyFailed && !isPlaying) LoadingSpinner(palette, size = 32)
                        if (isThisPlaying && storyFailed) TvActionChip("Retry", palette, highlighted = true) { retryPlayback() }
                        TvActionChip("Prev", palette) {
                            if (isThisPlaying) controller?.seekToPreviousMediaItem() else resumeCard(activeCard)
                        }
                        TvActionChip(
                            label = if (isThisPlaying && isPlaying) "Pause" else "Play",
                            palette = palette,
                            highlighted = true,
                            modifier = Modifier.focusRequester(playFocus),
                        ) {
                            val mc = controller ?: return@TvActionChip
                            if (!isThisPlaying) resumeCard(activeCard)
                            else if (mc.isPlaying) mc.pause()
                            else mc.play()
                        }
                        TvActionChip("Next", palette) {
                            if (isThisPlaying) controller?.seekToNextMediaItem() else resumeCard(activeCard)
                        }
                    }
                    // Stories books only: each press moves to the next speed, wrapping after 2x.
                    if (activeCard.isStories()) {
                        var cardSpeed by remember(activeCard.slug) { mutableStateOf(api.speedFor(activeCard)) }
                        TvActionChip("Speed ${formatSpeed(cardSpeed)}", palette) {
                            val next = PLAYBACK_SPEEDS[(PLAYBACK_SPEEDS.indexOf(cardSpeed) + 1) % PLAYBACK_SPEEDS.size]
                            api.setSpeed(activeCard.slug, next)
                            cardSpeed = next
                            if (isThisPlaying) controller?.setPlaybackSpeed(next)
                        }
                    }
                    TvDownloadChip(activeCard, palette)
                }

                // Right: D-Pad Track List. Opens at the current track, not track 1.
                val listState = rememberLazyListState(initialFirstVisibleItemIndex = trkIdx.coerceAtLeast(0))
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(activeCard.tracks) { idx, trk ->
                        var focused by remember { mutableStateOf(false) }
                        val active = isThisPlaying && idx == trkIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .tvFocusRing(focused, palette, RoundedCornerShape(12.dp))
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (active) palette.activeTrackBg else palette.surface)
                                .onFocusChanged { focused = it.isFocused }
                                .focusable()
                                .clickable { playCard(activeCard, idx) }
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("${idx + 1}", color = if (active) palette.accentInk else palette.muted, fontFamily = HeadingFont, fontWeight = FontWeight.Bold)
                            Text(trk.title, color = palette.ink, fontFamily = HeadingFont, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text(formatMs((trk.duration * 1000).toLong()), color = palette.muted, fontSize = 16.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TvActionChip(
    label: String,
    palette: LanternPalette,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Surface(
        color = if (highlighted) palette.colorScheme.primary else palette.surface,
        shape = RoundedCornerShape(999.dp),
        modifier = modifier
            .tvFocusRing(focused, palette, RoundedCornerShape(999.dp), if (highlighted) palette.ink else palette.accent)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (highlighted) palette.colorScheme.onPrimary else palette.ink,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 18.sp,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp),
        )
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    return "${totalSec / 60}:${String.format("%02d", totalSec % 60)}"
}

/** What's playing, with the transport buttons, on the home screen. Focus lands on Play/Pause. */
@Composable
fun TvNowPlaying(
    card: LanternCard,
    trackIdx: Int,
    isPlaying: Boolean,
    loading: Boolean,
    failed: Boolean,
    onRetry: () -> Unit,
    palette: LanternPalette,
    playFocus: FocusRequester,
    onPrev: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onOpen: () -> Unit,
) {
    val track = card.tracks.getOrNull(trackIdx)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .shadow(4.dp, RoundedCornerShape(16.dp), clip = false)
            .border(1.dp, palette.border, RoundedCornerShape(16.dp))
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surface)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)).background(palette.pixelBg),
            contentAlignment = Alignment.Center,
        ) {
            CoverImage(
                model = track?.iconUrl ?: card.displayCoverUrl(),
                title = card.title,
                palette = palette,
                contentDescription = null,
                filterQuality = FilterQuality.None,
                modifier = Modifier.size(36.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(track?.title ?: card.title, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (failed) {
                Text(STORY_LOAD_ERROR, color = palette.dangerInk, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Text(card.title, color = palette.muted, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (loading) LoadingSpinner(palette, size = 32)
        if (failed) TvActionChip("Retry", palette, onClick = onRetry)
        TvActionChip("Prev", palette, onClick = onPrev)
        TvActionChip(if (isPlaying) "Pause" else "Play", palette, highlighted = true, modifier = Modifier.focusRequester(playFocus), onClick = onToggle)
        TvActionChip("Next", palette, onClick = onNext)
        TvActionChip("Open book", palette, onClick = onOpen)
    }
}
