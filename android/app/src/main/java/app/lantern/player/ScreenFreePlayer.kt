package app.lantern.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val SCREEN_FREE_HELP = "Tap the picture to pause. Hold it to leave."
private const val GREEN_HELP = "\nGreen shows your books. Tap one to play it."
/** All the buttons are this big, this far from the edge of the screen. */
private val BUTTON = 72.dp
private val EDGE = 16.dp
private val RED = Color(0xFFE04A20)
private val GREEN = Color(0xFF15804A)
private const val HELP_MS = 9_000L
private const val DIM_AFTER_MS = 10_000L
/** Against OLED burn-in: everything moves a little this often, and after a minute alone only a dim, wandering picture is left. */
private const val DRIFT_MS = 30_000L
private const val AWAY_AFTER_MS = 60_000L
private val DRIFT = 4.dp
private const val VOLUME_SHOWN_MS = 1_500L
private const val PICK_MS = 6_000L
/** The height of a card for its width. */
private const val CARD_TALL = 1011f / 638f

/**
 * The phone as a plain audio player: a black screen with the small track icon in the middle and nothing to look at.
 * Red buttons change the track and the volume. Only the buttons and the picture do anything, so a hand on the black does not.
 * Holding the picture asks to leave; Back never leaves, it only shows how to.
 */
@Composable
fun ScreenFreePlayer(
    card: LanternCard?,
    trackIdx: Int,
    palette: LanternPalette,
    isPlaying: Boolean,
    loading: Boolean,
    failed: Boolean,
    /** Quiet hours or the daily limit: only a moon shows and only leaving works. */
    resting: Boolean,
    volumePct: Int,
    /** The books behind the green button; none hides it. */
    favorites: List<LanternCard>,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onPlayPause: () -> Unit,
    onVolume: (up: Boolean) -> Unit,
    onPlayBook: (LanternCard) -> Unit,
    onLeave: () -> Unit,
) {
    var showHelp by rememberSaveable { mutableStateOf(true) }
    // Counts touches, so the timers below start over at each one.
    var touches by remember { mutableIntStateOf(0) }
    var pickedBook by remember(card?.slug) { mutableStateOf<Int?>(null) }
    val book = pickedBook?.let(favorites::getOrNull)
    val hasGreen = favorites.isNotEmpty() && !resting
    var volumeTouch by remember { mutableIntStateOf(0) }
    var volumeShown by remember { mutableStateOf(false) }
    var dimmed by remember { mutableStateOf(false) }
    var away by remember { mutableStateOf(false) }
    var driftStep by remember { mutableIntStateOf(0) }

    BackHandler { showHelp = true; touches++ }
    LaunchedEffect(showHelp) { if (showHelp) { delay(HELP_MS); showHelp = false } }
    LaunchedEffect(volumeTouch) {
        if (volumeTouch > 0) { volumeShown = true; delay(VOLUME_SHOWN_MS); volumeShown = false }
    }
    // A book that was found but not started goes away by itself.
    LaunchedEffect(pickedBook) { if (pickedBook != null) { delay(PICK_MS); pickedBook = null } }
    LaunchedEffect(touches, card?.slug, trackIdx) { dimmed = false; delay(DIM_AFTER_MS); dimmed = true }
    // Not started over by a new track, or a book with short tracks would light the buttons all night.
    LaunchedEffect(touches, card?.slug) { away = false; delay(AWAY_AFTER_MS); away = true }
    LaunchedEffect(Unit) { while (true) { delay(DRIFT_MS); driftStep++ } }
    ScreenFreeWindow(keepOn = isPlaying)

    fun look(step: Int) { touches++; pickedBook = screenFreeFavorite(pickedBook, step, favorites.size) }
    fun volume(up: Boolean) { touches++; onVolume(up); volumeTouch++ }
    fun tapPicture() {
        touches++
        when {
            resting -> Unit
            book != null -> { onPlayBook(book); pickedBook = null }
            else -> onPlayPause()
        }
    }
    // Lambdas, not a reference like ::tapPicture: those to a local function compare equal, so the first one would be kept for good.
    val currentTapPicture by rememberUpdatedState { tapPicture() }
    val currentLeave by rememberUpdatedState(onLeave)

    Box(
        // A touch on the black only lights the screen up again.
        modifier = Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { touches++ } },
    ) {
        val track = card?.tracks?.getOrNull(trackIdx)
        val (driftX, driftY) = screenFreeDrift(driftStep)
        val config = LocalConfiguration.current
        // Alone, the picture wanders up and down the middle third, clear of the places of the hidden buttons.
        val wanderX by animateDpAsState(if (away) ((config.screenWidthDp.dp / 3 - 96.dp) / 2).coerceAtLeast(DRIFT) * driftX else DRIFT * driftX, label = "wanderX")
        val wanderY by animateDpAsState(if (away) config.screenHeightDp.dp / 4 * driftY else DRIFT * driftY, label = "wanderY")
        val wander = Modifier.offset { IntOffset(wanderX.roundToPx(), wanderY.roundToPx()) }
        val drift = Modifier.offset(DRIFT * driftX, DRIFT * driftY)
        val iconAlpha by animateFloatAsState(
            when {
                book != null || volumeShown -> 1f
                card == null || loading || !isPlaying || dimmed || away -> 0.4f
                else -> 0.9f
            },
            label = "icon",
        )
        // For a screen reader: the drawn buttons are its buttons, and the picture is play and pause.
        val title = card?.let { it.tracks.getOrNull(trackIdx)?.title ?: it.title }
        val middleLabel = when {
            resting -> "Time to rest"
            book != null -> "Play ${book.title}"
            title == null -> "Nothing playing"
            else -> "${if (isPlaying) "Pause" else "Play"}, $title"
        }
        // The next book's cover is as big as fits between the buttons; upright there are buttons below it too, sideways only the dots.
        val upright = config.screenHeightDp > config.screenWidthDp
        val bookHeight = minOf(
            (config.screenWidthDp.dp - (BUTTON + EDGE * 2) * 2).coerceAtMost(320.dp) * CARD_TALL,
            config.screenHeightDp.dp - if (upright) (BUTTON + EDGE * 3) * 2 else 80.dp,
        )
        Box(
            wander.align(Alignment.Center).alpha(iconAlpha)
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        // Null: still held when the time was up. False: the system took the touch away, not a tap.
                        when (withTimeoutOrNull(LONG_PRESS_MS) { tryAwaitRelease() }) {
                            null -> currentLeave()
                            true -> currentTapPicture()
                            false -> Unit
                        }
                    })
                }
                .clearAndSetSemantics {
                    role = Role.Button
                    contentDescription = middleLabel
                    onClick { tapPicture(); true }
                    customActions = listOf(CustomAccessibilityAction("Leave screen-free mode") { onLeave(); true })
                },
        ) {
            when {
                resting -> Text("🌙", fontSize = 56.sp)
                book != null -> CoverImage(
                    model = book.displayCoverUrl(),
                    title = book.title,
                    palette = palette,
                    contentDescription = null,
                    modifier = Modifier.size(width = bookHeight / CARD_TALL, height = bookHeight).clip(RoundedCornerShape(16.dp)),
                )
                // Nothing playing: the lantern waits for a card.
                card == null -> Image(
                    painter = painterResource(R.drawable.lantern_logo),
                    contentDescription = null,
                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)),
                )
                else -> CoverImage(
                    model = track?.iconUrl ?: card.displayCoverUrl(),
                    title = "",
                    palette = palette,
                    contentDescription = null,
                    filterQuality = FilterQuality.None,
                    modifier = Modifier.size(96.dp),
                )
            }
        }

        // One small sign under the picture, never more.
        Box(wander.align(Alignment.Center).offset(y = if (book != null) bookHeight / 2 + 20.dp else 84.dp), contentAlignment = Alignment.Center) {
            val quiet = Color.White.copy(alpha = 0.6f)
            when {
                resting -> Unit
                volumeShown -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val lit = screenFreeVolumeDots(volumePct)
                    repeat(10) { i ->
                        Box(Modifier.size(7.dp).background(if (i < lit) Color.White else Color.White.copy(alpha = 0.2f), CircleShape))
                    }
                }
                book != null -> Unit
                failed -> Icon(Icons.Default.Refresh, contentDescription = null, tint = quiet, modifier = Modifier.size(24.dp))
                card != null && !isPlaying && !loading -> Icon(Icons.Default.Pause, contentDescription = null, tint = quiet, modifier = Modifier.size(24.dp))
            }
        }

        if (!resting) {
            val controlsAlpha by animateFloatAsState(
                when {
                    book != null -> 1f
                    away -> 0f
                    dimmed -> 0.4f
                    else -> 1f
                },
                label = "controls",
            )
            val wake = { touches++; Unit }
            ScreenFreeButton(
                Icons.Default.SkipPrevious, if (book != null) "Previous book" else "Previous track", RED, controlsAlpha, away, wake,
                drift.align(Alignment.CenterStart).padding(start = EDGE),
            ) { if (book != null) look(-1) else { touches++; onPrev() } }
            ScreenFreeButton(
                Icons.Default.SkipNext, if (book != null) "Next book" else "Next track", RED, controlsAlpha, away, wake,
                drift.align(Alignment.CenterEnd).padding(end = EDGE),
            ) { if (book != null) look(1) else { touches++; onNext() } }
            Row(drift.align(Alignment.BottomStart).padding(start = EDGE, bottom = EDGE), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ScreenFreeButton(Icons.AutoMirrored.Filled.VolumeDown, "Volume down", RED, controlsAlpha, away, wake) { volume(false) }
                ScreenFreeButton(Icons.AutoMirrored.Filled.VolumeUp, "Volume up", RED, controlsAlpha, away, wake) { volume(true) }
            }
            if (hasGreen) {
                ScreenFreeButton(
                    null, if (book != null) "My books, ${book.title} shown" else "My books", GREEN, controlsAlpha, away, wake,
                    drift.align(Alignment.BottomEnd).padding(end = EDGE, bottom = EDGE),
                ) { look(1) }
            }
        }

        if (showHelp && book == null) {
            // On an upright phone the words sit above the bottom buttons; on its side they sit between them.
            Text(
                SCREEN_FREE_HELP + if (hasGreen) GREEN_HELP else "",
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.BottomCenter).padding(
                    start = if (upright) 24.dp else 188.dp, end = if (upright) 24.dp else 188.dp, bottom = if (upright) 128.dp else 16.dp,
                ).widthIn(max = 480.dp),
            )
        }
    }
}

/** One round button. While the buttons are [hidden], a touch on one only calls [onWake]; a screen reader always gets [onTap]. */
@Composable
private fun ScreenFreeButton(
    icon: ImageVector?,
    label: String,
    color: Color,
    /** Fades only the drawing: a screen reader skips a button that is itself see-through. */
    alpha: Float,
    hidden: Boolean,
    onWake: () -> Unit,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    val currentTouch by rememberUpdatedState(if (hidden) onWake else onTap)
    Box(
        modifier.size(BUTTON)
            .pointerInput(Unit) {
                detectTapGestures(onPress = { pressed = true; tryAwaitRelease(); pressed = false }, onTap = { currentTouch() })
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = label
                onClick { onTap(); true }
            },
    ) {
        Box(
            Modifier.fillMaxSize().alpha(alpha).background(color, CircleShape)
                .background(if (pressed) Color.White.copy(alpha = 0.25f) else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (icon != null) Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(BUTTON / 2))
        }
    }
}

/** Hides the clock and the navigation bar, and keeps the black screen awake while a book plays so the buttons keep working. */
@Composable
private fun ScreenFreeWindow(keepOn: Boolean) {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? android.app.Activity)?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    DisposableEffect(view, keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }
}
