package app.lantern.player

import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.input.nestedscroll.nestedScroll
import android.app.ActivityManager
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import java.io.IOException
import android.net.ConnectivityManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val CreamBg = Color(0xFFF6F2EA)
private val CardSurface = Color(0xFFFFFDF9)
private val AltSurface = Color(0xFFF0EBE1)
private val LanternOrange = Color(0xFFF25C2A)
private val InkDark = Color(0xFF1F1B16)
private val MutedText = Color(0xFF6C6358)
private fun currentMinutes(): Int = java.time.LocalTime.now().let { it.hour * 60 + it.minute }

private val PixelDark = Color(0xFF151419)

class MainActivity : FragmentActivity() {
    private lateinit var api: LanternApi
    private var controllerFuture: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        api = LanternApi(this)
        pinWanted = savedInstanceState?.getBoolean("pinned") == true
        // A tag that opened the app is one tap. After a rotation or a restore the same intent comes back with a
        // saved state, or from the recents list: neither is a new tap.
        if (savedInstanceState == null && intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            NfcTaps.onIntent(intent)
            OpenBookRequests.onIntent(intent)
            ShareRequests.onIntent(intent)
        }

        setContent {
            var themeSetting by remember { mutableStateOf(api.themeSetting) }
            var darkFrom by remember { mutableStateOf(api.scheduleDarkFrom) }
            var lightFrom by remember { mutableStateOf(api.scheduleLightFrom) }
            val systemDark = isSystemInDarkTheme()
            var nowMinutes by remember { mutableStateOf(currentMinutes()) }
            // The schedule flips the app at the set time: re-check every 30s and when the app comes back.
            LaunchedEffect(Unit) {
                while (true) {
                    delay(30_000)
                    nowMinutes = currentMinutes()
                }
            }
            DisposableEffect(Unit) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) nowMinutes = currentMinutes()
                }
                this@MainActivity.lifecycle.addObserver(observer)
                onDispose { this@MainActivity.lifecycle.removeObserver(observer) }
            }
            val themeMode = effectiveThemeMode(themeSetting.choice, themeSetting.darkStyle, systemDark, darkFrom, lightFrom, nowMinutes)
            val palette = lanternPaletteFor(themeMode)
            // Dark clock and icons on the cream theme, light ones on the dark themes.
            LaunchedEffect(palette) {
                val lightBars = themeMode == AppThemeMode.LIGHT
                window.statusBarColor = palette.bg.toArgb()
                window.navigationBarColor = palette.bg.toArgb()
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).run {
                    isAppearanceLightStatusBars = lightBars
                    isAppearanceLightNavigationBars = lightBars
                }
            }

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
              val aiTools = remember { AiTools() }
              CompositionLocalProvider(LocalDownloads provides downloads, LocalAiTools provides aiTools) {
                LanternApp(
                    api = api,
                    activity = this,
                    palette = palette,
                    themeSetting = themeSetting,
                    onSetTheme = {
                        themeSetting = it
                        api.themeSetting = it
                    },
                    scheduleDarkFrom = darkFrom,
                    scheduleLightFrom = lightFrom,
                    onSetSchedule = { dark, light ->
                        darkFrom = dark
                        lightFrom = light
                        api.scheduleDarkFrom = dark
                        api.scheduleLightFrom = light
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

    private var pinWanted = false

    /** Screen pinning while the parent lock is on, so a kid can't swipe out of the app. */
    fun setPinned(pinned: Boolean) {
        pinWanted = pinned
        applyPin()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("pinned", pinWanted)
    }

    private fun applyPin() {
        val state = getSystemService(ActivityManager::class.java).lockTaskModeState
        val isPinned = state != ActivityManager.LOCK_TASK_MODE_NONE
        runCatching {
            if (pinWanted && !isPinned) startLockTask()
            else if (!pinWanted && isPinned) stopLockTask()
        }
    }

    // The activity is single-task: a tag held or a link shared while Lantern is open arrives here, once per tap.
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        NfcTaps.onIntent(intent)
        OpenBookRequests.onIntent(intent)
        ShareRequests.onIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!pinWanted) applyPin()
        enableNfcReading(this)
    }

    override fun onPause() {
        disableNfcReading(this)
        super.onPause()
    }

    override fun onDestroy() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        // Closing the app ends the choice: the next launch asks "Who's listening?" again, and so does the car.
        if (isFinishing) ProfileChoice.set(false)
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanternApp(
    api: LanternApi,
    activity: FragmentActivity,
    palette: LanternPalette,
    themeSetting: ThemeSetting,
    onSetTheme: (ThemeSetting) -> Unit,
    scheduleDarkFrom: Int,
    scheduleLightFrom: Int,
    onSetSchedule: (darkFrom: Int, lightFrom: Int) -> Unit,
    onInitController: ((MediaController) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf(api.savedUser) }
    var cards by remember { mutableStateOf<List<LanternCard>>(emptyList()) }
    var playingCard by remember { mutableStateOf<LanternCard?>(null) }
    // The open card is kept as its slug so it survives a rotation, text-size or theme change; the card itself
    // is looked up in the loaded library (and may arrive a moment after the screen is back).
    var selectedSlug by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedCard = resolveSelectedCard(selectedSlug, cards, playingCard)
    // True once the first library answer (or failure) is in, so a restored player waits instead of flashing the library.
    var libraryLoaded by remember { mutableStateOf(false) }
    // False while [cards] is empty or only the saved copy of the last answer; see [LibraryStore].
    var libraryFresh by remember { mutableStateOf(false) }
    /** Every answer of fetchLibrary goes on screen through here. */
    fun showFreshLibrary(list: List<LanternCard>) {
        cards = list
        libraryFresh = true
    }
    // A tap on a book of the saved copy, waiting a moment for the fresh library.
    var resumeJob by remember { mutableStateOf<Job?>(null) }
    var resumingSlug by remember { mutableStateOf<String?>(null) }
    fun cancelResume() {
        resumeJob?.cancel()
        resumeJob = null
        resumingSlug = null
    }
    // Until the first library answer of this launch or profile choice, the checks give up on connecting early.
    val firstChecks = remember(user?.id) { java.util.concurrent.atomic.AtomicBoolean(true) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshJob by remember { mutableStateOf<Job?>(null) }
    var currentTrackIdx by remember { mutableIntStateOf(0) }
    var isPlaying by remember { mutableStateOf(false) }
    // The repeat mode of the player (the cast player while casting): off, the whole card or one track.
    var playerRepeat by remember { mutableIntStateOf(Player.REPEAT_MODE_OFF) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var volumePct by remember { mutableIntStateOf((api.savedUser?.maxVolume ?: 100).coerceAtMost(85)) }
    // Only the lock button turns this on; it survives rotation.
    var kidLocked by rememberSaveable { mutableStateOf(false) }
    var showUnlockDialog by remember { mutableStateOf(false) }
    // The black screen-free player covers everything until a grown-up leaves it; it survives rotation.
    var screenFree by rememberSaveable { mutableStateOf(false) }
    // The open screens are saved so a rotation, text-size or theme change keeps the user where they were.
    var showAdminScreen by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    // The server admin's pages, opened from the account menu.
    var showAdminPage by rememberSaveable { mutableStateOf(false) }
    // The Cards page (make a card), opened from the account menu by the server admin or a parent who may add cards.
    var showCardsPage by rememberSaveable { mutableStateOf(false) }
    // Who had those screens open. A different person (or a locked phone) never lands on a restored adult screen.
    var screenOwner by rememberSaveable { mutableStateOf(user?.id) }
    remember {
        val kept = restoredScreens(
            OpenScreens(showSettings, showAdminScreen, showAdminPage, showCardsPage, selectedSlug),
            owner = screenOwner, userId = user?.id, role = user?.role, kidLocked = kidLocked, serverAdmin = user?.serverAdmin == true,
            addCards = user?.addCards,
        )
        showSettings = kept.settings
        showAdminScreen = kept.family
        showAdminPage = kept.admin
        showCardsPage = kept.cards
        selectedSlug = kept.cardSlug
        true
    }
    LaunchedEffect(user?.id) { screenOwner = user?.id }
    val cardsBack = remember { CardsBack() }
    // A duplicated card's draft, until the Cards page has opened it.
    var draftToOpen by remember { mutableStateOf<DraftStart?>(null) }
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    // Set when an adult chooses a password over the profile picker on this launch.
    var usePassword by remember { mutableStateOf(false) }
    var showInvite by rememberSaveable { mutableStateOf(false) }
    // The picker shows on every launch of a home device; this is set once a profile (or password) got us in.
    var profileChosen by rememberSaveable { mutableStateOf(false) }
    // The playback service (the car) has no screen: it learns here whether a person was chosen on this launch.
    LaunchedEffect(profileChosen) { ProfileChoice.set(profileChosen) }
    // "Switch profile" returns to the picker without opening the saved profile again until the next launch.
    var autoSuppressed by rememberSaveable { mutableStateOf(false) }
    // Households to choose from after a password sign-in (an adult in several).
    var chooseFrom by remember { mutableStateOf<List<HouseholdInfo>?>(null) }
    var chooseError by remember { mutableStateOf("") }
    // Who this account is on the server (server admin flag, households); refetched after a household switch.
    var me by remember { mutableStateOf<MeInfo?>(null) }
    var meVersion by remember { mutableIntStateOf(0) }
    // Locking needs a parent PIN to unlock with. Checked with the server whenever the lock state changes.
    var canLock by remember { mutableStateOf(true) }
    val context = androidx.compose.ui.platform.LocalContext.current
    // Downloads, the stored offline rules and listening waiting to sync for whoever is signed in.
    val offlineStore = remember { Offline.get(activity.applicationContext) }
    LaunchedEffect(user) {
        val u = user
        // Reads the stored downloads and rules from disk, so off the main thread.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { offlineStore.bind(u?.id, u?.role != "kid") }
        if (u != null) {
            OfflineSync.run(api)
            offlineStore.refresh()
        }
    }
    // What the streaming cache holds of this library, for the cover badges and the Downloads page.
    WhileOpen(cards, everyMs = CACHED_AUDIO_REFRESH_MS) {
        CachedAudio.show(cards)
        CachedAudio.refresh(activity.applicationContext)
    }
    // Keep my shelf: soon after the shelf, Up Next, progress or the setting change, run it once things settle.
    val shelfKey = remember(cards, offlineStore.shelfOn, offlineStore.shelfGb) {
        listOf(offlineStore.shelfOn, offlineStore.shelfGb, cards.filter { it.inUpNext || it.isInProgress() || !it.onShelf }.map { listOf(it.slug, it.inUpNext, it.onShelf, it.isInProgress()) })
    }
    LaunchedEffect(user?.id, shelfKey) {
        if (user != null && offlineStore.shelfOn) {
            kotlinx.coroutines.delay(5_000L)
            OfflineSync.runShelf(api)
        }
    }
    LaunchedEffect(user, kidLocked, showSettings) { if (user != null && !kidLocked) canLock = api.canLock(quick = firstChecks.get()) }
    var recapStatus by remember { mutableStateOf<RecapStatus?>(null) }
    var showRecap by remember { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedCategory by rememberSaveable { mutableStateOf("all") }
    var selectedCollection by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedLanguage by rememberSaveable { mutableStateOf("all") }
    var selectedAge by rememberSaveable { mutableStateOf("all") }
    var sortBy by rememberSaveable { mutableStateOf("title") }
    // Kept here, not inside the grids, so the scroll position survives rotation and a visit to a card.
    val libraryGridState = rememberLazyGridState()
    val collectionGridState = rememberLazyGridState()
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var loadingError by remember { mutableStateOf<String?>(null) }
    // Set when the server stops accepting the saved sign-in; handled once signOutNow exists below.
    var sessionExpired by remember { mutableStateOf(false) }
    // Set while quiet hours or the daily limit apply to this account; shows the rest screen.
    var rest by remember { mutableStateOf<Rest?>(null) }
    var storyLoading by remember { mutableStateOf(false) }
    var storyFailed by remember { mutableStateOf(false) }
    // A child's refused book ("Locked to one audiobook", "Not on your shelf"), in friendly words.
    var childNotice by remember { mutableStateOf<String?>(null) }
    // More books: parent PIN, then the whole library with "Add to shelf".
    var showMoreBooks by remember { mutableStateOf(false) }
    // The book the player holds, as the player reports it. A book started elsewhere (a widget, a car, a tag)
    // shows up here and is picked up below.
    var playerSlug by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        onInitController { mc ->
            controller = mc
            SleepTimer.baseVolume = volumePct / 100f
            // While casting, the player's volume is the receiver's: leave it alone.
            if (!SleepTimer.fading && !Casting.isCasting) mc.volume = volumePct / 100f
            mc.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                // A pause or play while a tapped book waits means something else is wanted now.
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    cancelResume()
                }

                override fun onRepeatModeChanged(repeatMode: Int) {
                    playerRepeat = repeatMode
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    currentTrackIdx = mc.currentMediaItemIndex.coerceAtLeast(0)
                    val slug = slugOfMediaId(mediaItem?.mediaId)
                    // Another book was started from elsewhere.
                    if (slug != playerSlug) cancelResume()
                    playerSlug = slug
                }
            })
            playerSlug = slugOfMediaId(mc.currentMediaItem?.mediaId)
            playerRepeat = mc.repeatMode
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
                                if (lib != null) showFreshLibrary(lib)
                                val note = refusalAfterFailure(failed, fresh?.childRules, lib.orEmpty().map { it.slug }.toSet())
                                if (note != null) {
                                    childNotice = note
                                    mc.run { stop(); clearMediaItems() }
                                    playingCard = null
                                    selectedSlug = null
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

    // The open card is gone from the library (or never was): fall back to the library list.
    LaunchedEffect(selectedSlug, selectedCard, libraryLoaded, libraryFresh, cards) {
        if (selectedSlug != null && selectedCard == null && mayCloseMissingBook(libraryLoaded, libraryFresh, cards.isNotEmpty())) selectedSlug = null
    }

    // The player service may be playing a book this screen did not start: after the screen is rebuilt, or when a
    // widget, car or tag started it. Pick that book up without touching the player.
    LaunchedEffect(controller, cards, playerSlug) {
        val mc = controller ?: return@LaunchedEffect
        val slug = playerSlug ?: return@LaunchedEffect
        if (playingCard?.slug == slug || rest != null || mc.mediaItemCount == 0) return@LaunchedEffect
        val listed = cards.firstOrNull { it.slug == slug }
        // The book as it was started is newer than the saved copy.
        val started = PlaybackRegistry.find(user?.id, slug)
        val card = (if (libraryFresh) listed ?: started else started ?: listed) ?: return@LaunchedEffect
        playingCard = card
        currentTrackIdx = mc.currentMediaItemIndex.coerceAtLeast(0)
        isPlaying = mc.isPlaying
    }

    // A card whose tracks were rearranged is loaded again, at the same track, so nothing plays or saves under old numbers.
    LaunchedEffect(controller, cards) {
        val mc = controller ?: return@LaunchedEffect
        val slug = slugOfMediaId(mc.currentMediaItem?.mediaId) ?: return@LaunchedEffect
        val started = PlaybackRegistry.find(user?.id, slug) ?: playingCard?.takeIf { it.slug == slug } ?: return@LaunchedEffect
        val fresh = cards.firstOrNull { it.slug == slug } ?: return@LaunchedEffect
        // Only newer: a saved library may still hold the order before this one.
        if ((fresh.tracksChangedAt ?: 0.0) <= (started.tracksChangedAt ?: 0.0)) return@LaunchedEffect
        val index = sameTrack(started.tracks, mc.currentMediaItemIndex, fresh.tracks)
        if (index == null) {
            mc.pause()
            mc.clearMediaItems()
            playingCard = null
        } else {
            playingCard = fresh
            playerSlug = slug
            currentTrackIdx = index
            mc.playLanternCard(api, fresh, index, mc.currentPosition, mc.repeatMode, play = mc.playWhenReady)
        }
    }

    // The service stops playback when the account rests; show the rest screen right away.
    LaunchedEffect(Unit) {
        PlaybackRestSignal.events.collect { rest = it }
    }

    // Notification, lock-screen and headset buttons can start playback too: while resting, stop it and drop
    // the queue so nothing plays from the buffer. The saved resume position stays on the server.
    LaunchedEffect(rest, isPlaying) {
        if (rest != null) {
            cancelResume()
            controller?.run { pause(); stop(); clearMediaItems() }
            playingCard = null
        }
    }

    // While something plays, look again every minute so a kid stops soon after quiet hours start.
    WhileOpen(user, isPlaying, everyMs = 60_000L) {
        if (user != null && isPlaying) api.fetchRest().onSuccess { rest = it }
    }

    LaunchedEffect(user) {
        if (user != null) {
            volumePct = (user?.maxVolume ?: 100).coerceAtMost(85)
            SleepTimer.baseVolume = volumePct / 100f
            if (!SleepTimer.fading && !Casting.isCasting) controller?.volume = volumePct / 100f
        }
    }

    // The volume bar follows the receiver while casting (its own 0..20 steps, capped like the phone) and the phone
    // again afterwards. The phone's own volume is never written to the receiver.
    LaunchedEffect(Casting.device, controller) {
        val mc = controller ?: return@LaunchedEffect
        val maxVolume = user?.maxVolume ?: 100
        if (Casting.isCasting) {
            val steps = runCatching { mc.deviceVolume }.getOrDefault(0)
            volumePct = castStepsToPct(castVolumeCorrection(steps, maxVolume) ?: steps)
        } else if (user != null) {
            volumePct = maxVolume.coerceAtMost(85)
            if (!SleepTimer.fading) mc.volume = volumePct / 100f
        }
    }

    // Who may cast: an adult any device; a child by the rules the server gave them and the family's device list.
    var castFamily by remember { mutableStateOf<CastDevicesInfo?>(null) }
    val castAdult = user?.role.let { it != null && it != "kid" }
    val castMode = me?.childRules?.castMode
    LaunchedEffect(user?.username, castAdult, castMode, Casting.available) {
        castFamily = null
        if (user != null && Casting.available && (castAdult || castMode == CAST_CHOSEN)) {
            api.fetchCastDevices().onSuccess { castFamily = it }
        }
    }
    val castRights = castRightsOf(castAdult, castMode, castFamily?.devices)

    // The last library shows at once on a launch or a profile choice; the refresh below then replaces it.
    val rulesLoaded = me != null
    LaunchedEffect(user?.id, user?.role, rulesLoaded) {
        val u = user ?: return@LaunchedEffect
        fun mayShow() = maySavedLibraryShow(
            libraryFresh, cards.isNotEmpty(), u.role == "kid", me != null, ConnectionState.offline,
            context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null,
        )
        if (!mayShow()) return@LaunchedEffect
        val (saved, shelves) = api.savedLibrary() ?: return@LaunchedEffect
        if (user?.id != u.id || api.signedInUserId != u.id || !mayShow()) return@LaunchedEffect
        cards = saved
        loadingError = null
        if (api.ageShelves.value?.userId != u.id) api.ageShelves.value = shelves
    }

    // Children's curated shelves, for the button on a parent's library cards.
    var curated by remember { mutableStateOf(CuratedShelves()) }
    var curatedJob by remember { mutableStateOf<Job?>(null) }
    // One change at a time per child, so their answers arrive in order.
    val shelfLocks = remember { HashMap<String, Mutex>() }
    fun clearCurated() {
        curatedJob?.cancel()
        curated = curated.cleared()
    }
    // In the background: the library never waits for this. A failure keeps what was there, so an older server never
    // shows the button and a short network failure doesn't take it away.
    fun loadCurated() {
        curatedJob?.cancel()
        if (!canManageFamily(user?.role)) return
        curatedJob = scope.launch {
            // A change that finished while the list was on its way may not be in it: ask again.
            repeat(3) {
                val before = curated.settled
                val answer = api.fetchCuratedShelves()
                if (curated.settled == before) {
                    answer.onSuccess { curated = curated.loaded(it) }
                    return@launch
                }
            }
        }
    }

    // One refresh of the library and the rest times, for the timer, a pull down and "Try again". [fresh] asks about
    // the rest times again even if they were just read; [quick] is the first try of a launch.
    suspend fun loadLibrary(fresh: Boolean = false, quick: Boolean = false): Result<List<LanternCard>> {
        val result = api.fetchLibrary(quick = quick)
        // A quick try that did not get through is followed at once by one with the usual timeouts.
        val retrying = retryAfterQuickCheck(quick, result.exceptionOrNull(), ConnectionState.offline)
        result
            .onSuccess {
                showFreshLibrary(it)
                libraryLoaded = true
                loadingError = null
                loadCurated()
                // Back online: send what was listened offline and refresh the downloads' rules.
                if (!ConnectionState.offline) OfflineSync.run(api)
            }
            // A missed refresh is no reason to interrupt a library that is already showing.
            .onFailure {
                if (dropSavedLibrary(!libraryLoaded, showingSavedLibrary(libraryFresh, cards.isNotEmpty()), it is IOException, retrying)) {
                    cancelResume()
                    cards = emptyList()
                }
                // The retry is then still the first answer about the saved copy on screen.
                if (!retrying || cards.isEmpty()) libraryLoaded = true
                if (it is SessionExpired) sessionExpired = true
                else if (cards.isEmpty()) loadingError = friendlyError(it)
            }
        // Also learn when quiet hours or the limit start or end; a failed check keeps what is shown.
        if (!retrying) {
            api.fetchRest(fresh, quick).onSuccess { rest = it }
        }
        return result
    }

    // Lantern Recap: checked on start, on every return to the app and twice an hour.
    WhileOpen(user, everyMs = 30 * 60_000L) {
        recapStatus = if (user != null) api.recapStatus().getOrNull() else null
    }

    LaunchedEffect(kidLocked, user) {
        (activity as? MainActivity)?.setPinned(kidLocked && user != null)
    }

    // Poll the playback position. Listening reports and offline recording run in the playback service.
    LaunchedEffect(controller, playingCard, isPlaying) {
        while (true) {
            val mc = controller
            val card = playingCard
            if (mc != null && card != null) {
                positionMs = mc.currentPosition.coerceAtLeast(0L)
                durationMs = mc.duration.takeIf { it > 0 } ?: ((card.tracks.getOrNull(currentTrackIdx)?.duration ?: 0.0) * 1000).toLong()
            }
            delay(500)
        }
    }

    fun playCard(card: LanternCard, startTrackIdx: Int, startPosMs: Long = 0L) {
        val mc = controller ?: return
        cancelResume()
        playingCard = card
        playerSlug = card.slug
        currentTrackIdx = startTrackIdx
        storyFailed = false
        // A track of the book already loaded (track list, resume, retry) keeps its repeat; another book starts with none.
        val mode = repeatModeForStart(slugOfMediaId(mc.currentMediaItem?.mediaId), card.slug, mc.repeatMode)
        mc.playLanternCard(api, card, startTrackIdx, startPosMs, mode)
    }

    fun resumeNow(card: LanternCard) {
        val (idx, posMs) = card.resumePoint()
        playCard(card, idx, posMs)
    }

    // The saved copy's listening position may be old, and playing from it would overwrite a newer one: wait a moment
    // for the fresh library first.
    fun resumeCard(card: LanternCard) {
        cancelResume()
        if (!showingSavedLibrary(libraryFresh, cards.isNotEmpty())) {
            resumeNow(card)
            return
        }
        resumingSlug = card.slug
        resumeJob = scope.launch {
            withTimeoutOrNull(SAVED_RESUME_WAIT_MS) { snapshotFlow { libraryFresh }.first { it } }
            resumeJob = null
            resumingSlug = null
            val latest = cardToResume(libraryFresh, card, cards)
            if (latest != null) {
                resumeNow(latest)
            } else {
                val note = refusalAfterFailure(card.slug, me?.childRules, cards.map { it.slug }.toSet()) ?: CAR_NOT_FOUND_TEXT
                if (user?.role == "kid" && !screenFree) childNotice = note
                else Toast.makeText(context, note, Toast.LENGTH_LONG).show()
            }
        }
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

    // Cards already looked up for their original name this run (a card is tried once).
    val nfcNameAttempts = remember { NfcNameAttempts() }
    // Linking a card to a book, or handing it on (a parent): in memory only, so a card link is never saved.
    var nfcFlow by remember { mutableStateOf<NfcFlowState?>(null) }
    // An original card being added to the library (server admin): its link is dropped once it has been sent.
    var nfcAdd by remember { mutableStateOf<PendingCardLink?>(null) }
    // The linked card being changed from the "Change" on the snackbar.
    var nfcEdit by remember { mutableStateOf<NfcLink?>(null) }
    val snackbar = remember { SnackbarHostState() }

    // A shared YouTube link waiting for its person (the picker, the parent PIN), then for the YouTube page.
    var pendingShare by remember { mutableStateOf<SharedLink?>(null) }
    var youtubeShare by remember { mutableStateOf<String?>(null) }

    // Drops everything the last profile or household had open.
    fun clearSessionState() {
        pendingShare = null
        youtubeShare = null
        // A parent's linked cards belong to one family; a child's copy stays for use with no connection.
        if (user?.role != "kid") api.forgetNfcLinks()
        nfcFlow = null
        nfcEdit = null
        nfcAdd = null
        cancelResume()
        refreshJob?.cancel()
        refreshing = false
        snackbar.currentSnackbarData?.dismiss()
        controller?.run { stop(); clearMediaItems() }
        SleepTimer.set(SleepTimer.OFF)
        screenFree = false
        showAdminScreen = false
        showAdminPage = false
        showCardsPage = false
        rest = null
        storyFailed = false
        selectedSlug = null
        playingCard = null
        cards = emptyList()
        libraryFresh = false
        libraryLoaded = false
        clearCurated()
        selectedCategory = "all"
        selectedCollection = null
        selectedLanguage = "all"
        selectedAge = "all"
        showSettings = false
        showMoreBooks = false
        childNotice = null
        me = null
    }

    // The device token stays, so the picker comes back. [suppressAuto] keeps the saved profile from opening again.
    fun signOutNow(suppressAuto: Boolean = false) {
        clearSessionState()
        // "Switch profile" keeps the saved library; a real sign-out does not. The id goes with the logout.
        val person = api.signedInUserId ?: user?.id
        api.logout()
        if (!suppressAuto) api.forgetSavedLibrary(person)
        user = null
        usePassword = false
        profileChosen = false
        if (suppressAuto) autoSuppressed = true
    }

    // "Switch profile" on a phone that is no home device yet: make it one first, then show the picker.
    var switchPinDialog by remember { mutableStateOf(false) }
    fun switchProfileNow() {
        if (api.familyToken != null) { signOutNow(suppressAuto = true); return }
        scope.launch {
            // Never signs out unless the device token was saved.
            api.makeHomeDevice(null, Build.MODEL ?: "Phone").fold(
                { signOutNow(suppressAuto = true) },
                { e ->
                    when {
                        e is SessionExpired -> sessionExpired = true
                        e is FamilyException && e.code == 403 ->
                            if (canLock) switchPinDialog = true
                            else Toast.makeText(context, "Set a parent PIN first", Toast.LENGTH_LONG).show()
                        e is java.io.IOException -> Toast.makeText(context, "Couldn't reach the server. You're still signed in.", Toast.LENGTH_LONG).show()
                        else -> Toast.makeText(context, friendlyError(e, "Couldn't switch profile"), Toast.LENGTH_LONG).show()
                    }
                },
            )
        }
    }

    // Tapping an NFC card: find the book and play it through the same checked path as a widget or a car.
    // A card tapped at the profile picker waits there (for two minutes) and plays once someone is chosen.
    var pendingTap by remember { mutableStateOf<NfcTap.Card?>(null) }
    val pickerShowing = api.familyToken != null && !usePassword && !profileChosen && chooseFrom == null
    fun notice(text: String) {
        if (selectedSlug != null || screenFree) Toast.makeText(context, text, Toast.LENGTH_LONG).show() else childNotice = text
    }
    fun showBook(slug: String) {
        showSettings = false; showAdminScreen = false; showAdminPage = false; showCardsPage = false
        selectedSlug = slug
    }
    fun playTap(tap: NfcTap) {
        scope.launch {
            handleNfcTap(
                tap, api, context, controller, playingCard,
                childRules = me?.childRules,
                mayLink = !kidLocked && !screenFree && canManageFamily(user?.role),
                onRest = { rest = it },
                onExpired = { sessionExpired = true },
                mayAdd = mayAddCards(user?.serverAdmin == true, !kidLocked && !screenFree && canManageFamily(user?.role), user?.addCards),
                onNotice = { notice(it) },
                onShow = { showBook(it) },
                onLinkCard = { nfcFlow = it },
                onFillName = { id, link ->
                    // In the background, never delaying the card: no notice when it fails.
                    if (nfcNameAttempts.first(id)) {
                        val owner = api.signedInUserId
                        NfcLookupScope.scope.launch {
                            val found = lookUpCardName(link, id)
                            if (found != null && nfcLateFillAllowed(true, owner, api.signedInUserId)) api.fillNfcOriginalTitle(id, found)
                        }
                    }
                },
                onOfferChange = { id, res, cardLink ->
                    scope.launch {
                        snackbar.currentSnackbarData?.dismiss()
                        val shown = snackbar.showSnackbar(nfcChangeText(res), nfcChangeLabel(res), duration = SnackbarDuration.Long)
                        if (shown == SnackbarResult.ActionPerformed && nfcFlow == null && nfcEdit == null) {
                            // A linked card is changed in place; an own-book card starts at the book list.
                            val link = res.link
                            if (res.source == PlaySource.LINKED && link != null) nfcEdit = link else nfcFlow = NfcFlowState(id, true, cardLink = cardLink)
                        }
                    }
                },
            )
        }
    }
    // A "Change" offered to a parent goes away when the phone is locked or someone else is chosen.
    LaunchedEffect(kidLocked, user?.id) {
        snackbar.currentSnackbarData?.dismiss()
        nfcFlow = null
        nfcEdit = null
        nfcAdd = null
    }
    LaunchedEffect(Unit) {
        NfcTaps.taps.collect { tap ->
            val now = android.os.SystemClock.elapsedRealtime()
            val dialogOpen = showUnlockDialog || switchPinDialog || chooseFrom != null || showRecap || showMoreBooks || NfcTaps.linking
            if (dialogOpen || !isFreshTap(tap.at, now)) return@collect
            // A kid's rules (story lock, shelf) arrive a moment after a cold start: a card waits for them (see below).
            val waitingForRules = user?.role == "kid" && me == null
            if (user != null && !pickerShowing && !(waitingForRules && tap is NfcTap.Card)) {
                pendingTap = null
                playTap(tap)
            } else if ((pickerShowing || (user != null && waitingForRules)) && tap is NfcTap.Card) {
                pendingTap = tap
            }
        }
    }
    // The widget's cover or title: show that book (the library decides whether this person has it). Never starts it.
    LaunchedEffect(Unit) {
        OpenBookRequests.slugs.collect { slug ->
            val dialogOpen = showUnlockDialog || switchPinDialog || chooseFrom != null || showRecap || showMoreBooks || NfcTaps.linking
            if (dialogOpen || user == null || pickerShowing) return@collect
            showSettings = false; showAdminScreen = false; showAdminPage = false; showCardsPage = false
            selectedSlug = slug
        }
    }
    // A card kept at the picker: played once a profile is in, dropped after two minutes.
    // A cold start from a card (a tag or a card link) reaches here before the picker or the child's rules are in.
    LaunchedEffect(pendingTap, pickerShowing, user, me) {
        val tap = pendingTap ?: return@LaunchedEffect
        if (pickerShowing || user == null) {
            delay((NFC_PENDING_MS - (android.os.SystemClock.elapsedRealtime() - tap.at)).coerceAtLeast(0L))
            if (pendingTap === tap) pendingTap = null
            return@LaunchedEffect
        }
        // The rules of a child's shelf are still loading: wait for them, but never past a few seconds (offline, say).
        if (user?.role == "kid" && me == null) delay(NFC_RULES_WAIT_MS)
        pendingTap = null
        if (isFreshTap(tap.at, android.os.SystemClock.elapsedRealtime())) playTap(tap)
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
        api.chooseHousehold(h.id, Build.MODEL ?: "Phone")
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
            api.fetchMe(quick = firstChecks.get())
                .onSuccess {
                    me = it
                    // The server admin flag may have changed since the sign-in answer.
                    api.savedUser?.let { saved -> if (saved != user) user = saved }
                }
                .onFailure { if (it is SessionExpired) sessionExpired = true }
        }
    }

    LaunchedEffect(sessionExpired) {
        if (sessionExpired) {
            sessionExpired = false
            signOutNow()
        }
    }

    // A child's rules (story lock, curated shelf) as they are now. [reload] also loads the library when they changed.
    suspend fun refreshChildRules(reload: Boolean, fresh: Boolean = false, quick: Boolean = false): Result<MeInfo> {
        val result = api.fetchMe(fresh, quick)
        result
            .onSuccess { fresh ->
                val changed = rulesChanged(me, fresh)
                me = fresh
                // A browse unlock left over from a closed More books must not keep the whole library open.
                if (shouldEndStaleUnlock(fresh.parentUnlocked, showMoreBooks, childView(user?.role, fresh.childRules))) {
                    api.endUnlock()
                    if (reload) api.fetchLibrary().onSuccess { showFreshLibrary(it) }
                } else if (changed && reload) {
                    api.fetchLibrary().onSuccess { showFreshLibrary(it) }
                }
            }
            .onFailure { if (it is SessionExpired) sessionExpired = true }
        return result
    }

    // A child's rules (story lock, curated shelf) can change while the app sleeps: look again on every return
    // and every few minutes, and reload the library when they did.
    WhileOpen(user, everyMs = LIBRARY_REFRESH_MS) {
        if (user != null && user?.role == "kid") refreshChildRules(reload = true, quick = firstChecks.get())
    }

    WhileOpen(user, everyMs = LIBRARY_REFRESH_MS) {
        if (user == null) return@WhileOpen
        val quick = firstChecks.get()
        val first = loadLibrary(quick = quick)
        firstChecks.set(false)
        // The server may only be slow to reach: what shows with no connection is up, now try with the usual timeouts.
        if (retryAfterQuickCheck(quick, first.exceptionOrNull(), ConnectionState.offline)) {
            loadLibrary()
            if (user?.role == "kid") {
                refreshChildRules(reload = false)
            } else {
                api.fetchMe()
                    .onSuccess { me = it; api.savedUser?.let { saved -> if (saved != user) user = saved } }
                    .onFailure { if (it is SessionExpired) sessionExpired = true }
            }
            if (!kidLocked) canLock = api.canLock()
        }
    }

    // Pull down, or "Try again": the same refresh as the timers, saying so when it could not reach the server.
    fun refreshNow() {
        if (refreshing) return
        refreshing = true
        refreshJob = scope.launch {
            try {
                val rules = if (user?.role == "kid") refreshChildRules(reload = false, fresh = true) else null
                val library = loadLibrary(fresh = true)
                val failures = listOfNotNull(rules?.exceptionOrNull(), library.exceptionOrNull())
                if (failures.none { it is SessionExpired } && (failures.isNotEmpty() || ConnectionState.offline)) {
                    // Apart from this job: the spinner must not wait for the message to go.
                    scope.launch {
                        snackbar.currentSnackbarData?.dismiss()
                        snackbar.showSnackbar("Couldn't refresh. Try again.")
                    }
                }
            } finally {
                refreshing = false
            }
        }
    }

    // The Family screen is where the curated rule and shelves are changed: look again on the way back.
    var familyWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(showAdminScreen) {
        if (!showAdminScreen && familyWasOpen) loadCurated()
        familyWasOpen = showAdminScreen
    }

    fun toggleShelf(card: LanternCard, childId: String) {
        val child = curated.children.firstOrNull { it.id == childId } ?: return
        val next = curated.begin(childId, card.slug) ?: return
        curated = next
        val add = next.pending.getValue(ShelfPick(childId, card.slug))
        fun say(text: String) {
            snackbar.currentSnackbarData?.dismiss()
            // Apart from the change: the next one must not wait for the message to go.
            scope.launch { snackbar.showSnackbar(text) }
        }
        scope.launch {
            shelfLocks.getOrPut(childId) { Mutex() }.withLock {
                // Signed out or switched meanwhile: send nothing, show nothing.
                if (curated.generation != next.generation) return@withLock
                val result = api.setOnChildShelf(childId, card.slug, add)
                if (curated.generation != next.generation) return@withLock
                result
                    .onSuccess {
                        curated = curated.succeeded(childId, card.slug, it)
                        say(shelfDoneText(child.username, add))
                    }
                    .onFailure {
                        curated = curated.failed(childId, card.slug)
                        if (it is SessionExpired) sessionExpired = true
                        else say(friendlyError(it, "Couldn't change ${child.username}'s shelf"))
                    }
            }
        }
    }

    // Done, Back or five quiet minutes: hide the other books again and reload the child's own shelf.
    fun closeMoreBooks() {
        if (!showMoreBooks) return
        showMoreBooks = false
        scope.launch {
            api.endUnlock()
            api.fetchLibrary().onSuccess { showFreshLibrary(it); loadingError = null }
            api.fetchMe().onSuccess { me = it }
        }
    }

    fun triggerBiometricUnlock(onSuccess: () -> Unit, onFallbackPin: () -> Unit) {
        val bm = BiometricManager.from(activity)
        val canAuth = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            onFallbackPin()
            return
        }
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFallbackPin()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Parent Unlock")
            .setSubtitle("Use biometrics to unlock parent controls")
            .setNegativeButtonText("Use PIN")
            .build()
        prompt.authenticate(info)
    }

    LaunchedEffect(Unit) { ShareRequests.links.collect { pendingShare = it } }
    // Like a tapped card, a shared link waits (two minutes at most) for someone to be chosen. A locked phone asks
    // for the parent PIN first. It only ever opens the YouTube page and looks the link up.
    LaunchedEffect(pendingShare, pickerShowing, user?.id, chooseFrom, kidLocked) {
        val share = pendingShare ?: return@LaunchedEffect
        fun drop(text: String?) {
            pendingShare = null
            if (text != null) Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        }
        val url = share.url ?: return@LaunchedEffect drop(NO_YOUTUBE_LINK)
        val left = NFC_PENDING_MS - (android.os.SystemClock.elapsedRealtime() - share.at)
        if (left <= 0) return@LaunchedEffect drop(null)
        if (user == null || pickerShowing || chooseFrom != null) {
            delay(left)
            return@LaunchedEffect drop(null)
        }
        val serverAdmin = user?.serverAdmin == true
        if (!serverAdmin) return@LaunchedEffect drop(shareRefusal(serverAdmin = false, configured = false))
        if (screenFree) return@LaunchedEffect drop("Leave screen-free first, then share again.")
        if (kidLocked) {
            triggerBiometricUnlock(onSuccess = { kidLocked = false }, onFallbackPin = { showUnlockDialog = true })
            delay(left)
            return@LaunchedEffect drop(null)
        }
        api.youtubeStatus().fold(
            onSuccess = { status ->
                val no = shareRefusal(serverAdmin, status.configured)
                if (no == null) {
                    showSettings = false; showAdminScreen = false; showAdminPage = false; showRecap = false
                    selectedSlug = null
                    youtubeShare = url
                    showCardsPage = true
                }
                drop(no)
            },
            onFailure = {
                if (it is SessionExpired) sessionExpired = true
                drop("Couldn't reach the server. Share it again.")
            },
        )
    }

    // Not while pinned: the install screen is blocked there, and kids shouldn't update.
    UpdatePrompt(enabled = user == null || (!kidLocked && !screenFree))

    chooseFrom?.let { households ->
        HouseholdChooser(
            palette = palette,
            tv = false,
            households = households,
            error = chooseError,
            onPick = { h ->
                chooseError = ""
                scope.launch {
                    api.chooseHousehold(h.id, Build.MODEL ?: "Phone")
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
            tv = false,
            autoSuppressed = autoSuppressed,
            onPicked = {
                // Never show the last person's library to the next one, even when theirs cannot be loaded.
                if (it.id != user?.id) {
                    cancelResume()
                    cards = emptyList()
                    libraryFresh = false
                    libraryLoaded = false
                    clearCurated()
                    me = null
                }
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
    if (user == null && showInvite) {
        InviteScreen(api = api, palette = palette, onBack = { showInvite = false }, onSignedIn = { showInvite = false; signedIn(it) })
        return
    }
    if (user == null) {
        LoginScreen(
            initialUrl = api.serverUrl,
            palette = palette,
            onHaveInvite = { showInvite = true },
            onLogin = { url, uname, pass, family, onErr ->
                scope.launch {
                    api.login(url, uname, pass, Build.MODEL ?: "Phone", family)
                        .onSuccess(::signedIn)
                        .onFailure { onErr(friendlyError(it, "Login failed"), it is FamilyNameNeeded) }
                }
            }
        )
        return
    }

    // One press of the volume buttons, capped like the server says; the receiver's volume while casting.
    fun changeVolume(up: Boolean) {
        val maxVol = user?.maxVolume ?: 100
        if (Casting.isCasting) {
            controller?.let { mc ->
                val steps = castVolumeAfterPress(mc.deviceVolume, up, maxVol)
                mc.setDeviceVolume(steps, 0)
                volumePct = castStepsToPct(steps)
            }
        } else {
            volumePct = (volumePct + if (up) 10 else -10).coerceIn(0, maxVol)
            SleepTimer.baseVolume = volumePct / 100f
            if (!SleepTimer.fading) controller?.volume = volumePct / 100f
        }
    }

    // The screen-free player locks the phone too when there is a parent PIN to unlock it with.
    fun startScreenFree(card: LanternCard?) {
        if (card != null && playingCard?.slug != card.slug) resumeCard(card)
        if (canLock) kidLocked = true
        showSettings = false
        screenFree = true
    }

    if (screenFree) {
        rest?.let { resting ->
            LaunchedEffect(resting) {
                while (true) {
                    delay(nextRestCheckMs(resting))
                    api.fetchRest().onSuccess { rest = it }
                }
            }
        }
        // Quiet hours empty the player: a tap afterwards carries on with the last book.
        var lastSlug by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(playingCard?.slug) { playingCard?.let { lastSlug = it.slug } }
        ScreenFreePlayer(
            // A tapped book still waiting to start shows right away.
            card = cards.firstOrNull { it.slug == resumingSlug } ?: playingCard,
            trackIdx = currentTrackIdx,
            palette = palette,
            isPlaying = isPlaying,
            loading = resumingSlug != null || (storyLoading && !storyFailed && !isPlaying),
            failed = storyFailed,
            resting = rest != null,
            volumePct = volumePct,
            favorites = remember(cards, me) {
                // One locked story, or a parent turned the green button off: nothing else to look through.
                if (!api.screenFreeGreen || childView(user?.role, me?.childRules) is ChildView.Story) emptyList() else screenFreeFavorites(cards)
            },
            onPrev = { controller?.let { if (playingCard != null) { it.seekToPreviousMediaItem(); it.play() } } },
            onNext = { controller?.let { if (playingCard != null && it.hasNextMediaItem()) { it.seekToNextMediaItem(); it.play() } } },
            onPlayPause = {
                val mc = controller
                val card = playingCard
                when {
                    mc == null -> Unit
                    card == null -> cards.firstOrNull { it.slug == lastSlug }?.let { resumeCard(it) }
                    storyFailed -> retryPlayback()
                    mc.isPlaying -> mc.pause()
                    // A finished book does nothing on play(): start it over.
                    mc.playbackState == Player.STATE_ENDED -> playCard(card, 0)
                    else -> mc.play()
                }
            },
            onVolume = { up -> changeVolume(up) },
            onPlayBook = { resumeCard(it) },
            onLeave = {
                if (kidLocked) triggerBiometricUnlock(
                    onSuccess = { kidLocked = false; screenFree = false },
                    onFallbackPin = { showUnlockDialog = true },
                ) else screenFree = false
            },
        )
        if (showUnlockDialog) {
            ParentPinDialog(
                hint = "Enter Parent PIN to leave screen-free mode.",
                onDismiss = { showUnlockDialog = false },
                onVerify = { pin, onErr ->
                    scope.launch {
                        if (api.verifyPin(pin)) {
                            kidLocked = false
                            showUnlockDialog = false
                            screenFree = false
                        } else {
                            onErr("Incorrect Parent PIN")
                        }
                    }
                },
            )
        }
        return
    }

    if (showMoreBooks && user?.role == "kid") {
        MoreBooksFlow(
            api = api,
            palette = palette,
            tv = false,
            onClose = { closeMoreBooks() },
            onSessionExpired = { sessionExpired = true },
        )
        return
    }

    // Rest wins over Recap: with rest set the Recap screen stays hidden and the rest overlay shows.
    if (showRecap && rest == null) {
        RecapScreen(
            api = api,
            onClose = { showRecap = false },
            onHide = {
                showRecap = false
                scope.launch {
                    api.dismissRecap()
                    recapStatus = api.recapStatus().getOrNull()
                }
            },
        )
        return
    }

    BackHandler(enabled = showSettings || showAdminPage || showCardsPage || showAdminScreen || selectedCard != null || selectedCollection != null) {
        if (showSettings) showSettings = false
        else if (showCardsPage) { if (!cardsBack.handle()) showCardsPage = false }
        else if (showAdminPage) showAdminPage = false
        else if (showAdminScreen) showAdminScreen = false
        else if (selectedCard == null) selectedCollection = null
        else selectedSlug = null
    }

    // Any adult (owner, parent, server admin) gets the parent features; only the server admin uploads.
    val isParent = canManageFamily(user?.role) && !kidLocked
    val isServerAdmin = user?.serverAdmin == true
    val mayAdd = mayAddCards(isServerAdmin, isParent, user?.addCards)
    val aiTools = LocalAiTools.current
    val hasAi = isServerAdmin && isParent
    LaunchedEffect(hasAi, user?.id, aiTools.version) {
        aiTools.admin = hasAi
        if (hasAi) aiTools.status = api.fetchAiStatus().getOrDefault(AiStatus.Unknown)
    }
    // "Set up AI" was tapped somewhere: the Admin page goes on to the right settings.
    LaunchedEffect(aiTools.wanted) {
        if (aiTools.wanted == null) return@LaunchedEffect
        showSettings = false; showAdminScreen = false; showCardsPage = false
        selectedSlug = null
        showAdminPage = true
    }
    val reviewDraft: ((DraftStart) -> Unit)? = if (!mayAdd) null else ({ draft ->
        showSettings = false; showAdminScreen = false; showAdminPage = false
        selectedSlug = null
        draftToOpen = draft
        showCardsPage = true
    })
    // The server admin can change a family's setting at any time: a parent's phone looks again on every return, and
    // more often while the Cards page is open.
    WhileOpen(user?.id, showCardsPage, everyMs = if (showCardsPage) CARDS_ACCESS_REFRESH_MS else LIBRARY_REFRESH_MS) {
        if (isParent && !isServerAdmin) {
            api.fetchMe()
                .onSuccess { fresh ->
                    me = fresh
                    api.savedUser?.let { saved -> if (saved != user) user = saved }
                }
                .onFailure { if (it is SessionExpired) sessionExpired = true }
        }
    }
    LaunchedEffect(showCardsPage, mayAdd) {
        if (showCardsPage && isParent && !mayAdd) {
            showCardsPage = false
            Toast.makeText(context, ADD_CARDS_OFF_NOTICE, Toast.LENGTH_LONG).show()
        }
    }
    // How many cards wait for the server admin, for the badge: on each return, now and then, and when the menu opens.
    var cardsWaiting by remember(user?.id) { mutableIntStateOf(0) }
    suspend fun countWaiting() {
        if (isServerAdmin && isParent) api.fetchWaitingCards().onSuccess { cardsWaiting = it.size }
    }
    WhileOpen(user?.id, isServerAdmin && isParent, everyMs = WAITING_CARDS_REFRESH_MS) { countWaiting() }
    // A child's rules decide what the library looks like: usual, curated shelf, or one locked story.
    val view = childView(user?.role, me?.childRules)
    LaunchedEffect(view) {
        if (view is ChildView.Story) {
            selectedSlug = null
            showAdminScreen = false
            showAdminPage = false
            showCardsPage = false
        }
    }
    // A server admin with no household role has no Family tabs; once me is loaded the Family menu row goes away.
    val hasHousehold = me == null || !isServerAdmin || householdTabs(familyTabs(me?.householdRole, false)).isNotEmpty()
    // Read on every pass (a cheap prefs lookup) so a device token that was just saved or dropped is never stale.
    val homeDevice = api.familyToken != null
    val requestUnlock = {
        triggerBiometricUnlock(
            onSuccess = { kidLocked = false },
            onFallbackPin = { showUnlockDialog = true },
        )
    }
    // A phone on its side has little height: the brand bar, chips and search scroll away with the library grid.
    val windowConfig = LocalConfiguration.current
    val shortWindow = isShortWindow(windowConfig.screenWidthDp, windowConfig.screenHeightDp)
    val libraryBrowse = shortWindow && isParent && selectedCard == null && !showSettings &&
        !(showCardsPage && isServerAdmin) && !(showAdminPage && isServerAdmin) && !showAdminScreen &&
        !(selectedSlug != null && !(libraryLoaded || (libraryFresh && cards.isNotEmpty())))
    val barBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    LaunchedEffect(libraryBrowse) {
        barBehavior.state.heightOffset = 0f
        barBehavior.state.contentOffset = 0f
    }
    Scaffold(
        snackbarHost = {
            SnackbarHost(snackbar) { data ->
                Snackbar(
                    modifier = Modifier.padding(12.dp),
                    shape = RoundedCornerShape(14.dp),
                    containerColor = palette.alt,
                    contentColor = palette.ink,
                    action = data.visuals.actionLabel?.let { label ->
                        { TextButton(onClick = { data.performAction() }, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) } }
                    },
                ) { Text(data.visuals.message) }
            }
        },
        modifier = if (libraryBrowse) Modifier.nestedScroll(barBehavior.nestedScrollConnection) else Modifier,
        containerColor = palette.bg,
        topBar = {
            TopAppBar(
                scrollBehavior = if (libraryBrowse) barBehavior else null,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = palette.bg, scrolledContainerColor = palette.bg),
                navigationIcon = {
                    if (showSettings) {
                        // These arrows do the same as the phone's own back, so a page inside Settings or Admin returns there.
                        IconButton(onClick = { backDispatcher?.onBackPressed() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    } else if (showCardsPage) {
                        IconButton(onClick = { if (!cardsBack.handle()) showCardsPage = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    } else if (showAdminPage) {
                        IconButton(onClick = { backDispatcher?.onBackPressed() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    } else if (showAdminScreen) {
                        IconButton(onClick = { backDispatcher?.onBackPressed() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    } else if (selectedCard != null) {
                        IconButton(onClick = { selectedSlug = null }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Library")
                        }
                    }
                },
                title = {
                    val isWordmark = !showSettings && !showAdminPage && !showCardsPage && !showAdminScreen && selectedCard == null
                    // Kid mode: hold the logo for 1.5 s to ask for the parent PIN (web TopBar long-press).
                    Row(
                        modifier = Modifier.holdToAsk(enabled = kidLocked && isWordmark) { requestUnlock() },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                    if (isWordmark) {
                        Image(
                            painter = painterResource(R.drawable.lantern_logo),
                            contentDescription = null,
                            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(11.dp)),
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(
                        text = when {
                            showSettings -> "Settings"
                            showAdminPage -> "Admin"
                            showCardsPage -> "Cards"
                            showAdminScreen -> "Family"
                            selectedCard != null -> ""
                            else -> "Lantern"
                        },
                        // Dongle runs small for its point size, so the wordmark is set larger.
                        fontSize = if (isWordmark) 44.sp else 20.sp,
                        // Trim the font's uneven spacing so the letters centre on the logo.
                        // The font still sits high by about 3dp.
                        modifier = if (isWordmark) Modifier.offset(y = 3.dp) else Modifier,
                        style = if (isWordmark) WordmarkStyle else LocalTextStyle.current,
                        fontFamily = if (isWordmark) WordmarkFont else null,
                        fontWeight = if (isWordmark) FontWeight.Normal else FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    }
                },
                actions = {
                    CastButton(palette, castRights, castFamily?.devices.orEmpty())
                    val openCard = selectedCard
                    if (openCard != null && !showSettings && !showAdminPage && !showCardsPage && !showAdminScreen && !kidLocked) {
                        IconButton(onClick = { startScreenFree(openCard) }) {
                            Icon(Icons.Default.MobileOff, contentDescription = "Screen-free mode", tint = palette.accent)
                        }
                    }
                    if (recapStatus?.show == true && showBrowsing(view) && !showSettings && !(kidLocked && selectedCard != null)) {
                        RecapPill(onClick = { showRecap = true })
                    }
                    if (SleepTimer.choice != SleepTimer.OFF && !showSettings && !(kidLocked && selectedCard != null)) {
                        // Icon only: a label here squeezes the app name out of the bar.
                        if (kidLocked) {
                            // Locked: only shows the time left, never opens Settings without the PIN.
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
                                Icon(Icons.Default.Bedtime, contentDescription = SleepTimer.status(), tint = palette.accent)
                                if (SleepTimer.choice > 0) {
                                    Text("${SleepTimer.leftMin} min", color = palette.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 4.dp))
                                }
                            }
                        } else IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Default.Bedtime, contentDescription = SleepTimer.status(), tint = palette.accent)
                        }
                    }
                    if (SleepTimer.choice == SleepTimer.OFF && !showSettings && !kidLocked && view is ChildView.Story) {
                        // Story lock: Settings (sleep timer, Switch profile) stays one tap away even with the timer off.
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "Settings", tint = palette.accent)
                        }
                    }
                    if (view is ChildView.Story) {
                        // Nothing to lock: the screen already holds one story.
                    } else if (kidLocked) {
                        // A quiet button for the grown-up: same unlock as long-pressing the logo.
                        TextButton(
                            onClick = { requestUnlock() },
                            colors = ButtonDefaults.textButtonColors(contentColor = palette.muted),
                        ) { Text("Parent", fontWeight = FontWeight.SemiBold) }
                    }

                    // Locked on a book: nothing to tap but the player and the parent lock.
                    if (!(kidLocked && selectedCard != null)) {
                        var avatarMenu by remember { mutableStateOf(false) }
                        LaunchedEffect(avatarMenu) { if (avatarMenu) countWaiting() }
                        val who = user
                        Box(modifier = Modifier.padding(start = 6.dp, end = 8.dp)) {
                            Surface(
                                onClick = { avatarMenu = true },
                                shape = CircleShape,
                                color = Color.Transparent,
                                modifier = Modifier.size(48.dp).semantics {
                                    contentDescription = if (cardsWaiting > 0) "Account menu, ${countText(cardsWaiting, "card")} waiting for you" else "Account menu"
                                },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    AvatarView(who?.username ?: "", who?.avatar, who?.color, who?.avatarUrl, 40.dp, description = null)
                                    waitingBadge(cardsWaiting)?.let { Badge(Modifier.align(Alignment.TopEnd)) { Text(it) } }
                                }
                            }
                            val menuRows = accountMenuLayout(kidLocked, isServerAdmin, isParent, hasHousehold, homeDevice, user?.addCards)
                            if (avatarMenu) AccountMenuCard(
                                palette = palette,
                                name = who?.username ?: "",
                                avatar = who?.avatar,
                                color = who?.color,
                                photoUrl = who?.avatarUrl,
                                roleLabel = accountLabel(who?.role, me?.householdRole, who?.serverAdmin == true),
                                showSettings = menuRows.settings && !showSettings,
                                showFamily = menuRows.family,
                                showAdmin = menuRows.admin,
                                showCards = menuRows.cards,
                                cardsWaiting = cardsWaiting,
                                onSupport = if (showsSupport(kidLocked, isParent, me?.supportHidden)) ({ openLink(context, TIP_URL); Unit }) else null,
                                // Gone at once; the server remembers it for their other devices.
                                onHideSupport = {
                                    me = me?.copy(supportHidden = true)
                                    scope.launch { api.hideSupport() }
                                },
                                showSwitch = menuRows.switchProfile,
                                onSwitch = { switchProfileNow() },
                                // The parent lock lives here. A story-locked child has nothing to lock.
                                lockLabel = if (!kidLocked && view !is ChildView.Story) (if (canLock) "Lock" else "Lock (set a parent PIN first)") else null,
                                lockEnabled = canLock,
                                onDismiss = { avatarMenu = false },
                                onSettings = {
                                    showAdminPage = false
                                    showCardsPage = false
                                    showSettings = true
                                },
                                // The household's Family screen: every unlocked adult with a household role.
                                onFamily = {
                                    showSettings = false
                                    showAdminPage = false
                                    showCardsPage = false
                                    selectedSlug = null
                                    showAdminScreen = true
                                },
                                // The server admin's pages: only for the server admin as an unlocked adult.
                                onAdmin = {
                                    showSettings = false
                                    showAdminScreen = false
                                    showCardsPage = false
                                    selectedSlug = null
                                    showAdminPage = true
                                },
                                // Make cards from audio or Audiobookshelf: next to Admin, for the same person.
                                onCards = {
                                    showSettings = false
                                    showAdminScreen = false
                                    showAdminPage = false
                                    selectedSlug = null
                                    showCardsPage = true
                                },
                                onLock = {
                                    if (!canLock) {
                                        android.widget.Toast.makeText(context, "Set a parent PIN in Admin to lock", android.widget.Toast.LENGTH_LONG).show()
                                    } else {
                                        kidLocked = true
                                        showAdminScreen = false
                                        showAdminPage = false
                                        showCardsPage = false
                                        showSettings = false
                                    }
                                },
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        val activeCard = selectedCard
        // No bottom bar: the content ends at the system navigation bar. The mini player is the exception:
        // it draws its own background under that bar and pads its content by the inset itself.
        val direction = LocalLayoutDirection.current
        val miniPlayerShown = playingCard != null && view !is ChildView.Story && activeCard == null &&
            !showSettings && !(showCardsPage && mayAdd) &&
            !(showAdminPage && isParent && isServerAdmin) && !(showAdminScreen && isParent)
        Box(
            modifier = Modifier
                .padding(
                    start = padding.calculateStartPadding(direction),
                    top = padding.calculateTopPadding(),
                    end = padding.calculateEndPadding(direction),
                    bottom = if (miniPlayerShown) 0.dp else padding.calculateBottomPadding(),
                )
                .fillMaxSize(),
        ) {
            if (showSettings) {
                PhoneSettings(
                    api = api,
                    playingCard = playingCard,
                    controller = controller,
                    palette = palette,
                    themeSetting = themeSetting,
                    onSetTheme = onSetTheme,
                    scheduleDarkFrom = scheduleDarkFrom,
                    scheduleLightFrom = scheduleLightFrom,
                    onSetSchedule = onSetSchedule,
                    locked = kidLocked,
                    kid = !canManageFamily(user?.role),
                    homeDevice = homeDevice,
                    hasHousehold = hasHousehold,
                    recapStatus = recapStatus,
                    onRecapEnabled = { on ->
                        scope.launch {
                            api.setRecapEnabled(on)
                            recapStatus = api.recapStatus().getOrNull()
                        }
                    },
                    onScreenFree = { startScreenFree(null) },
                    onShowRecap = {
                        scope.launch {
                            api.restoreRecap()
                            recapStatus = api.recapStatus().getOrNull()
                            showSettings = false
                            showRecap = true
                        }
                    },
                    onRefresh = {
                        api.fetchLibrary().fold(
                            onSuccess = { showFreshLibrary(it); loadingError = null; "${it.size} cards" },
                            onFailure = { "Couldn't reach the server" },
                        )
                    },
                    onSignOut = { signOutNow(suppressAuto = true) },
                    onSwitchProfile = { switchProfileNow() },
                    me = me,
                    cards = cards,
                    onSwitchHousehold = { h -> switchHousehold(h) },
                    onPlayerLayoutSaved = { user = api.savedUser },
                    onSessionExpired = { sessionExpired = true },
                )
            } else if (showCardsPage && mayAdd) {
                CardsScreen(
                    api = api,
                    palette = palette,
                    back = cardsBack,
                    cards = cards,
                    serverAdmin = isServerAdmin,
                    addCards = user?.addCards,
                    onWaiting = { cardsWaiting = it },
                    onOpenCard = { slug ->
                        api.fetchLibrary().fold(
                            onSuccess = { list ->
                                showFreshLibrary(list)
                                val found = list.firstOrNull { it.slug == slug }
                                if (found == null) "That card isn't in the library yet. Try again in a moment."
                                else { showCardsPage = false; selectedSlug = found.slug; null }
                            },
                            onFailure = { friendlyError(it, "Couldn't open the card") },
                        )
                    },
                    onLibraryChanged = { scope.launch { api.fetchLibrary().onSuccess { showFreshLibrary(it) } } },
                    onSessionExpired = { sessionExpired = true },
                    youtubeShare = youtubeShare,
                    onYoutubeShareTaken = { youtubeShare = null },
                    openDraft = draftToOpen,
                    onDraftOpened = { draftToOpen = null },
                )
            } else if (showAdminPage && isParent && isServerAdmin) {
                CompositionLocalProvider(LocalReviewDraft provides reviewDraft) { AdminDashboardScreen(
                    api = api,
                    palette = palette,
                    cards = cards,
                    onAccountChanged = { user = api.savedUser; meVersion++ },
                    onSessionExpired = { sessionExpired = true },
                    onCardsChanged = { showFreshLibrary(it) },
                    onRecapChanged = { scope.launch { recapStatus = api.recapStatus().getOrNull(); meVersion++ } },
                ) }
            } else if (showAdminScreen && isParent) {
                CompositionLocalProvider(LocalReviewDraft provides reviewDraft) { FamilyDashboardScreen(
                    api = api,
                    palette = palette,
                    cards = cards,
                    me = me,
                    accountName = user?.username.orEmpty(),
                    // A rename or ownership change alters this person's name and role: reread both.
                    onAccountChanged = { user = api.savedUser; meVersion++ },
                    onSessionExpired = { sessionExpired = true },
                ) }
            } else if (activeCard == null && selectedSlug != null && !(libraryLoaded || (libraryFresh && cards.isNotEmpty()))) {
                // A restored player waits for the library here, so the list doesn't flash first.
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingSpinner(palette) }
            } else if (activeCard == null) {
                Column(modifier = Modifier.fillMaxSize()) {
                    childNotice?.let { note ->
                        ChildNotice(note, palette, tv = false, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) { childNotice = null }
                    }
                    if (!isParent) {
                        val tapCard: (LanternCard) -> Unit = { card ->
                            if (playingCard?.slug == card.slug) {
                                cancelResume()
                                controller?.let { if (it.isPlaying) it.pause() else it.play() }
                            } else resumeCard(card)
                        }
                        if (view is ChildView.Story) {
                            val locked = storyCard(cards, view.slug)
                            val here = locked != null && playingCard?.slug == locked.slug
                            StoryLockScreen(
                                card = locked,
                                // A locked story may be newer than the saved copy: say nothing until the fresh answer.
                                loaded = me != null && !(locked == null && showingSavedLibrary(libraryFresh, cards.isNotEmpty())),
                                palette = palette,
                                tv = false,
                                here = here || (locked != null && resumingSlug == locked.slug),
                                playing = here && isPlaying,
                                loading = (here && storyLoading && !storyFailed) || (locked != null && resumingSlug == locked.slug),
                                trackIdx = currentTrackIdx,
                                progress = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
                                modifier = Modifier.weight(1f),
                                onTap = tapCard,
                            )
                        } else {
                            // Big covers that play on tap, no filters, pills or menus. A curated shelf keeps the parent's order.
                            val shelves by api.ageShelves.collectAsState()
                            val seed = rememberShuffleSeed()
                            val picked = remember(shelves, cards, user?.id, view, seed) {
                                pickedForYou(shelvesFor(shelves, user?.id), user?.id, cards, view is ChildView.Shelf, seed)
                            }
                            KidShelf(
                                picked = picked,
                                cards = cards,
                                palette = palette,
                                playingSlug = playingCard?.slug,
                                curated = view is ChildView.Shelf,
                                modifier = Modifier.weight(1f),
                                loadingSlug = resumingSlug,
                                refreshing = refreshing,
                                onRefresh = { refreshNow() },
                                onTap = tapCard,
                            )
                            if (showMoreBooks(view)) {
                                TextButton(
                                    onClick = { showMoreBooks = true },
                                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 4.dp),
                                ) { Text("More books", color = palette.muted, fontWeight = FontWeight.Bold) }
                            }
                        }
                    } else {
                    val age = remember(cards, selectedAge) { activeAge(cards, selectedAge) }
                    val filteredCards = remember(cards, searchQuery, selectedCategory, selectedCollection, selectedLanguage, age, sortBy) {
                        filterLibraryCards(cards, selectedCategory, selectedCollection, selectedLanguage, searchQuery, sortBy, age)
                    }
                    val openCollection = selectedCollection
                    val shelves by api.ageShelves.collectAsState()
                    val seed = rememberShuffleSeed()
                    val ageRows = remember(shelves, cards, user?.id, seed) { ageRows(shelvesFor(shelves, user?.id), cards, seed) }
                    // Chips, search and the open collection's title. In a short window the grid carries it as its first item.
                    val libraryHeader: @Composable () -> Unit = {
                        LibraryToolbar(
                            cards = cards,
                            palette = palette,
                            category = selectedCategory,
                            onCategory = {
                                selectedCategory = it
                                selectedCollection = null
                            },
                            query = searchQuery,
                            onQuery = { searchQuery = it },
                            language = selectedLanguage,
                            onLanguage = { selectedLanguage = it },
                            age = age,
                            onAge = { selectedAge = it },
                            sort = sortBy,
                            onSort = { sortBy = it },
                            onClear = {
                                searchQuery = ""
                                selectedLanguage = "all"
                                selectedAge = "all"
                                sortBy = "title"
                            },
                            horizontalPadding = if (shortWindow) 0.dp else 16.dp,
                        )
                        if (openCollection != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = if (shortWindow) 0.dp else 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconButton(onClick = { selectedCollection = null }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Collections")
                                }
                                Text(openCollection, color = palette.ink, fontSize = 19.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }
                    val noFamily = hasNoFamily(me, user?.role, isServerAdmin) && cards.isEmpty()
                    if (!shortWindow && !noFamily) libraryHeader()
                    val showCollections = selectedCategory == "collections" && openCollection == null
                    Box(modifier = Modifier.weight(1f)) {
                        if (noFamily) {
                            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    NO_FAMILY_MESSAGE, color = palette.ink, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                        } else if (cards.isNotEmpty() && filteredCards.isEmpty()) {
                            Column(Modifier.fillMaxSize().then(if (shortWindow) Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp) else Modifier)) {
                                if (shortWindow) libraryHeader()
                                LibraryEmptyState(
                                    query = searchQuery,
                                    palette = palette,
                                    canClear = searchQuery.isNotBlank() || selectedLanguage != "all" || age != "all" || selectedCategory != "all",
                                    onClear = {
                                        searchQuery = ""
                                        selectedLanguage = "all"
                                        selectedAge = "all"
                                        sortBy = "title"
                                        selectedCategory = "all"
                                        selectedCollection = null
                                    },
                                )
                            }
                        } else if (showCollections) {
                            CollectionGrid(
                                filteredCards, searchQuery, palette,
                                gridState = collectionGridState,
                                refreshing = refreshing,
                                onPull = { refreshNow() },
                                header = if (shortWindow) libraryHeader else null,
                            ) {
                                selectedCollection = it
                                searchQuery = "" // the search found this collection; show all of it
                            }
                        } else CompositionLocalProvider(LocalReviewDraft provides reviewDraft) { LibraryGridScreen(
                            curated = curated.children,
                            onToggleShelf = { card, childId -> toggleShelf(card, childId) },
                            ageRows = ageRows,
                            gridState = libraryGridState,
                            header = if (shortWindow) libraryHeader else null,
                            cards = filteredCards,
                            palette = palette,
                            showRows = selectedCategory == "all" && selectedLanguage == "all" && age == "all" && searchQuery.isBlank(),
                            error = loadingError,
                            parent = isParent,
                            api = api,
                            canEdit = isServerAdmin && isParent,
                            onSessionExpired = { sessionExpired = true },
                            onCardEdited = { edited ->
                                cards = cards.map { if (it.slug == edited.slug) edited else it }
                            },
                            onRefresh = { refreshNow() },
                            refreshing = refreshing,
                            onPull = { refreshNow() },
                            onOpenCard = { card ->
                                selectedSlug = card.slug
                                if (api.autoplay && playingCard?.slug != card.slug) resumeCard(card)
                            },
                            onPlayCard = { card ->
                                selectedSlug = card.slug
                                if (playingCard?.slug != card.slug) resumeCard(card) else { cancelResume(); controller?.play() }
                            },
                            onToggleUpNext = { card ->
                                val nextVal = !card.inUpNext
                                scope.launch {
                                    api.setUpNext(card.slug, nextVal).onSuccess {
                                        cards = cards.map { if (it.slug == card.slug) it.copy(inUpNext = nextVal) else it }
                                    }
                                }
                            },
                            onMarkFinished = { card ->
                                scope.launch {
                                    api.markFinished(card.slug).onSuccess {
                                        val lastTrack = card.tracks.lastOrNull()
                                        val dur = lastTrack?.duration ?: 0.0
                                        val doneProg = LanternProgress(
                                            trackNum = lastTrack?.num ?: 1,
                                            positionSec = dur,
                                            totalSec = dur,
                                            isFinished = true,
                                            updatedAt = System.currentTimeMillis() / 1000.0,
                                        )
                                        cards = cards.map { if (it.slug == card.slug) it.copy(progress = doneProg) else it }
                                    }
                                }
                            },
                            onClearProgress = { card ->
                                scope.launch {
                                    api.clearProgress(card.slug).onSuccess {
                                        cards = cards.map { if (it.slug == card.slug) it.copy(progress = null) else it }
                                    }
                                }
                            },
                        ) }
                    }
                    }
                    val miniCard = playingCard
                    if (miniCard != null && view !is ChildView.Story) {
                        val miniTrack = miniCard.tracks.getOrNull(currentTrackIdx)
                        Surface(
                            color = palette.surface,
                            shadowElevation = 8.dp,
                            modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "Open player") { selectedSlug = miniCard.slug },
                        ) {
                          Column(modifier = Modifier) {
                            LinearProgressIndicator(
                                progress = { if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f },
                                modifier = Modifier.fillMaxWidth().height(3.dp),
                                color = palette.accent,
                                trackColor = palette.alt,
                                drawStopIndicator = {},
                                gapSize = 0.dp,
                            )
                            Row(
                                modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = if (shortWindow) 2.dp else 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier.size(if (shortWindow) 36.dp else 40.dp).clip(RoundedCornerShape(10.dp)).background(palette.pixelBg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CoverImage(
                                        model = miniTrack?.iconUrl ?: miniCard.displayCoverUrl(),
                                        title = miniCard.title,
                                        palette = palette,
                                        contentDescription = null,
                                        filterQuality = FilterQuality.None,
                                        modifier = Modifier.size(28.dp),
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(miniTrack?.title ?: miniCard.title, color = palette.ink, fontWeight = FontWeight.Bold, maxLines = 1, overflow = scrollOverflow(), modifier = Modifier.scrollIfLong())
                                    if (storyFailed) {
                                        PlaybackErrorRow(palette, onRetry = { retryPlayback() }, compact = true)
                                    } else if (Casting.device != null) {
                                        CastingLine(palette, Casting.device!!)
                                    } else {
                                        Text(miniCard.title, fontSize = 12.sp, color = palette.muted, maxLines = 1, overflow = scrollOverflow(), modifier = Modifier.scrollIfLong())
                                    }
                                }
                                if (user?.playerLayout?.showSleep != false) SleepMenuChip(palette)
                                if (resumingSlug == miniCard.slug || (storyLoading && !storyFailed && !isPlaying)) {
                                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { LoadingSpinner(palette) }
                                } else {
                                    IconButton(
                                        onClick = {
                                            val mc = controller ?: return@IconButton
                                            if (mc.isPlaying) mc.pause() else mc.play()
                                        }
                                    ) {
                                        Icon(
                                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                            contentDescription = if (isPlaying) "Pause" else "Play",
                                        )
                                    }
                                }
                            }
                        }
                          }
                    }
                }
            } else {
                val isThisCardPlaying = playingCard?.slug == activeCard.slug
                val (resumeIdx, resumeMs) = activeCard.resumePoint()
                val activeTrackIdx = if (isThisCardPlaying) currentTrackIdx else resumeIdx
                var cardSpeed by remember(activeCard.slug) { mutableStateOf(api.speedFor(activeCard)) }

                KidPlayerScreen(
                    card = activeCard,
                    palette = palette,
                    layout = user?.playerLayout ?: STANDARD_PLAYER_LAYOUT,
                    activeTrackIdx = activeTrackIdx,
                    isPlaying = isThisCardPlaying && isPlaying,
                    // Repeat belongs to the loaded book: another card shows off and its button does nothing.
                    repeatMode = if (isThisCardPlaying) playerRepeat else Player.REPEAT_MODE_OFF,
                    onRepeat = { if (isThisCardPlaying) controller?.let { it.repeatMode = nextRepeatMode(it.repeatMode) } },
                    repeatEnabled = isThisCardPlaying,
                    loading = resumingSlug == activeCard.slug || (isThisCardPlaying && storyLoading && !storyFailed && !isPlaying),
                    failed = isThisCardPlaying && storyFailed,
                    onRetry = { retryPlayback() },
                    positionMs = if (isThisCardPlaying) positionMs else resumeMs,
                    durationMs = if (isThisCardPlaying) durationMs else ((activeCard.tracks.getOrNull(resumeIdx)?.duration ?: 0.0) * 1000).toLong(),
                    volumePct = volumePct,
                    speed = cardSpeed.takeIf { activeCard.isStories() },
                    onSpeed = { v ->
                        api.setSpeed(activeCard.slug, v)
                        cardSpeed = v
                        if (isThisCardPlaying) controller?.setPlaybackSpeed(v)
                    },
                    onTogglePlay = {
                        val mc = controller ?: return@KidPlayerScreen
                        if (!isThisCardPlaying) {
                            resumeCard(activeCard)
                        } else if (mc.isPlaying) {
                            mc.pause()
                        } else {
                            mc.play()
                        }
                    },
                    onPrev = {
                        val mc = controller ?: return@KidPlayerScreen
                        if (!isThisCardPlaying) resumeCard(activeCard)
                        else mc.seekToPreviousMediaItem()
                    },
                    onNext = {
                        val mc = controller ?: return@KidPlayerScreen
                        if (!isThisCardPlaying) resumeCard(activeCard)
                        else mc.seekToNextMediaItem()
                    },
                    onSeek = { ms ->
                        if (isThisCardPlaying) controller?.seekTo(ms)
                    },
                    onSelectTrack = { idx -> playCard(activeCard, idx) },
                    onVolDown = { changeVolume(false) },
                    onVolUp = { changeVolume(true) },
                    // A story-locked child has no other screen to go to.
                    onStop = if (view is ChildView.Story) null else ({
                        if (isThisCardPlaying) {
                            cancelResume()
                            controller?.run { pause(); stop(); clearMediaItems() }
                            playingCard = null
                        }
                        selectedSlug = null
                    }),
                )
            }
        }
    }

    rest?.let { resting ->
        RestScreen(
            rest = resting,
            palette = palette,
            onCheck = { api.fetchRest(fresh = true).onSuccess { rest = it } },
            // A locked device needs the parent PIN, so it cannot be signed out from here.
            grownUpLabel = if (kidLocked) "Grown-up? Unlock" else "Grown-up? Sign out",
            onGrownUp = { if (kidLocked) showUnlockDialog = true else signOutNow() },
        )
    }

    nfcFlow?.let { flow ->
        NfcLinkFlow(
            cardId = flow.cardId, startAtPicker = flow.startAtPicker, cards = cards, palette = palette, api = api,
            canLink = flow.canLink,
            openInLabel = flow.openInLabel,
            cardLink = flow.cardLink,
            onAdd = flow.addLink?.let { link -> { nfcFlow = null; nfcAdd = PendingCardLink(link) } },
            addNote = ADD_CARDS_ASK_NOTE.takeIf { needsApproval(user?.serverAdmin == true, user?.addCards) },
            lookupScope = NfcLookupScope.scope,
            onOpenIn = {
                val label = flow.openInLabel
                val link = flow.link
                nfcFlow = null
                if (label != null && (link == null || !OriginalApp.open(context, link))) {
                    Toast.makeText(context, nfcRelayFailedNotice(label), Toast.LENGTH_LONG).show()
                }
            },
            onSaved = { _, book ->
                nfcFlow = null
                Toast.makeText(context, nfcLinkSavedText(book.title), Toast.LENGTH_LONG).show()
            },
            onClose = { nfcFlow = null },
            onSessionExpired = { nfcFlow = null; sessionExpired = true },
        )
    }
    nfcAdd?.let { pending ->
        OriginalCardDialog(
            pending = pending, palette = palette, api = api,
            onAdded = { scope.launch { api.fetchLibrary().onSuccess { showFreshLibrary(it) } } },
            onPlay = { slug ->
                nfcAdd = null
                scope.launch {
                    launchFromCard(context, slug, NfcStartPlan.Load(null, null, false), { rest = it }, { sessionExpired = true }, { notice(it) }, { showBook(it) })
                }
            },
            onClose = { nfcAdd = null },
            onSessionExpired = { nfcAdd = null; sessionExpired = true },
        )
    }
    nfcEdit?.let { link ->
        NfcLinkEditor(
            link = link, cards = cards, palette = palette, api = api,
            canChange = true,
            onChanged = { _, text ->
                nfcEdit = null
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            },
            onClose = { nfcEdit = null },
            onSessionExpired = { nfcEdit = null; sessionExpired = true },
        )
    }
    if (switchPinDialog) {
        ParentPinDialog(
            title = "Switch profile",
            hint = "Enter your parent PIN to show everyone's profiles on this phone.",
            confirmLabel = "Continue",
            onDismiss = { switchPinDialog = false },
            onVerify = { pin, onErr ->
                scope.launch {
                    api.makeHomeDevice(pin, Build.MODEL ?: "Phone").fold(
                        { switchPinDialog = false; signOutNow(suppressAuto = true) },
                        { e ->
                            if (e is SessionExpired) { switchPinDialog = false; sessionExpired = true }
                            else if (e is java.io.IOException) onErr("Couldn't reach the server. You're still signed in.")
                            else onErr(friendlyError(e, "Couldn't switch profile"))
                        },
                    )
                }
            },
        )
    }

    if (showUnlockDialog) {
        ParentPinDialog(
            onDismiss = { showUnlockDialog = false; pendingShare = null },
            onVerify = { pin, onErr ->
                scope.launch {
                    if (api.verifyPin(pin)) {
                        kidLocked = false
                        showUnlockDialog = false
                        api.fetchRest().onSuccess { rest = it }
                    } else {
                        onErr("Incorrect Parent PIN")
                    }
                }
            }
        )
    }
}

@Composable
fun LoginScreen(
    initialUrl: String,
    palette: LanternPalette = lanternPaletteFor(AppThemeMode.LIGHT),
    onLogin: (String, String, String, String?, (String, Boolean) -> Unit) -> Unit,
    onHaveInvite: (() -> Unit)? = null,
) {
    var serverUrl by remember { mutableStateOf(initialUrl) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    // Shown only after the server says two accounts share the typed name.
    var needFamily by remember { mutableStateOf(false) }
    var family by remember { mutableStateOf("") }
    val familyFocus = remember { FocusRequester() }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(needFamily) { if (needFamily) runCatching { familyFocus.requestFocus() } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = palette.surface),
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        painter = painterResource(R.drawable.lantern_logo),
                        contentDescription = null,
                        modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text("Lantern", fontSize = 56.sp, fontFamily = WordmarkFont)
                }
                LanternField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = { Text("Server address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LanternField(
                    value = username,
                    onValueChange = {
                        if (it != username) { needFamily = false; family = "" }
                        username = it
                    },
                    label = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LanternField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (needFamily) {
                    LanternField(
                        value = family,
                        onValueChange = { family = it.take(60) },
                        label = { Text("Family name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().focusRequester(familyFocus),
                    )
                }
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
                Button(
                    onClick = {
                        error = null
                        onLogin(serverUrl, username, password, family.takeIf { needFamily }) { message, askFamily ->
                            error = message
                            if (askFamily) needFamily = true
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text("Sign In", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
                if (onHaveInvite != null) {
                    TextButton(onClick = onHaveInvite, modifier = Modifier.fillMaxWidth()) { Text("Have an invite link?") }
                }
            }
        }
    }
}



@Composable
fun ParentPinDialog(
    onDismiss: () -> Unit,
    onVerify: (String, (String) -> Unit) -> Unit,
    title: String = "Parent Unlock",
    hint: String = "Enter Parent PIN to unlock controls.",
    confirmLabel: String = "Unlock",
) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(hint)
                LanternField(
                    value = pin,
                    onValueChange = { pin = it },
                    label = { Text("Parent PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onVerify(pin) { error = it } }) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}


/**
 * What a tapped NFC tag does. A card is looked up in this person's library (downloads when offline) and played
 * through [PlaybackLauncher], which applies every rule a screen would. The book already playing just carries on.
 */
private suspend fun handleNfcTap(
    tap: NfcTap,
    api: LanternApi,
    context: android.content.Context,
    controller: MediaController?,
    playing: LanternCard?,
    childRules: ChildLimits?,
    mayLink: Boolean,
    mayAdd: Boolean,
    onRest: (Rest) -> Unit,
    onExpired: () -> Unit,
    onNotice: (String) -> Unit,
    onShow: (String) -> Unit,
    onLinkCard: (NfcFlowState) -> Unit,
    onFillName: (cardId: String, link: String) -> Unit,
    onOfferChange: (String, NfcResolution.Play, String?) -> Unit,
) {
    when (tap) {
        is NfcTap.Unreadable -> onNotice(NFC_UNREADABLE)
        is NfcTap.NotCard -> onNotice(NFC_NOT_A_CARD)
        is NfcTap.Card -> {
            val library = api.fetchLibrary()
            if (library.exceptionOrNull() is SessionExpired) { onExpired(); return }
            val cards = library.getOrNull()
            if (cards == null) { onNotice(friendlyError(library.exceptionOrNull())); return }
            // The family's links, from the server within a few seconds, else the copy kept on this phone.
            val answer = api.nfcLinks()
            if ((answer as? LanternApi.NfcLinksResult.Failed)?.error is SessionExpired) { onExpired(); return }
            val got = answer as? LanternApi.NfcLinksResult.Got
            val links = got?.links
            // A parent changes links only while signed in with the lock off and a live connection.
            val linkable = mayLink && got != null && !got.stale && !ConnectionState.offline
            val notInLibrary = nfcNotInLibraryNotice(childRules?.storyLock == true, childRules?.curated == true)
            var plan: NfcStartPlan = NfcStartPlan.Load(null, null, false)
            val card = when (val r = resolveNfcTap(tap.id, tap.original, cards, links, linkable)) {
                is NfcResolution.Play -> {
                    if (linkable && offerNfcChange(r, links, true)) onOfferChange(tap.id, r, tap.link)
                    // A linked card without a name gets one from its own page, for a parent only, without waiting for it.
                    val tapLink = tap.link
                    if (linkable && tap.original && tapLink != null && r.source == PlaySource.LINKED && r.link?.originalTitle == null) {
                        onFillName(tap.id, tapLink)
                    }
                    plan = planNfcStart(r, controller != null && playing?.slug == r.card.slug && controller.mediaItemCount > 0 &&
                        // A book that has ended or stopped does nothing on play(): load it again.
                        controller.playbackState != Player.STATE_ENDED && controller.playbackState != Player.STATE_IDLE)
                    r.card
                }
                is NfcResolution.Unknown -> {
                    // A child sees the shelf or story lock wording: an unknown card could be any book off the shelf.
                    // A parent (same rule as linking) may also hand an original card on to its own app; that works offline.
                    val label = if (tap.link != null && mayLink) OriginalApp.label(context) else null
                    val choices = nfcUnknownChoices(
                        r.canLink, mayLink, tap.link != null, label,
                        original = tap.original, live = got != null && !got.stale && !ConnectionState.offline, mayAdd = mayAdd,
                    )
                    // The link is kept for naming the card only for a parent who can link it right now.
                    val nameLink = tap.link.takeIf { tap.original && r.canLink && linkable }
                    if (choices.show) {
                        onLinkCard(
                            NfcFlowState(
                                tap.id, false, tap.link.takeIf { choices.openIn != null }, choices.canLink, choices.openIn, nameLink,
                                addLink = tap.link.takeIf { choices.canAdd },
                            ),
                        )
                    } else {
                        onNotice(notInLibrary)
                    }
                    return
                }
                NfcResolution.NotForYou -> { onNotice(notInLibrary); return }
            }
            val start = plan
            if (start is NfcStartPlan.CarryOn && controller != null) {
                controller.repeatMode = repeatModeOf(start.repeat)
                if (!controller.isPlaying) controller.play()
                onShow(card.slug)
                return
            }
            val load = start as? NfcStartPlan.Load ?: NfcStartPlan.Load(null, null, false)
            launchFromCard(context, card.slug, load, onRest, onExpired, onNotice, onShow)
        }
    }
}

/** Starts a book for a card through [PlaybackLauncher] and says how it went. */
private suspend fun launchFromCard(
    context: android.content.Context,
    slug: String,
    load: NfcStartPlan.Load,
    onRest: (Rest) -> Unit,
    onExpired: () -> Unit,
    onNotice: (String) -> Unit,
    onShow: (String) -> Unit,
) {
    when (val r = PlaybackLauncher.play(context, slug, load.trackIdx, load.posMs, load.repeat)) {
        LaunchResult.Started -> onShow(slug)
        LaunchResult.SignedOut -> onExpired()
        is LaunchResult.Resting -> onRest(r.rest)
        LaunchResult.NotFound -> onNotice(NFC_NOT_IN_LIBRARY)
        is LaunchResult.NotAllowed -> onNotice(r.message)
        LaunchResult.NotDownloaded -> onNotice("That book isn't on this phone. Connect to the internet to play it.")
        is LaunchResult.Failed -> onNotice(r.message)
    }
}
