package app.lantern.player

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import android.app.ActivityManager
import android.content.ComponentName
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.TextUnit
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
import java.util.UUID

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun KidPlayerScreen(
    card: LanternCard,
    palette: LanternPalette,
    activeTrackIdx: Int,
    isPlaying: Boolean,
    loading: Boolean,
    failed: Boolean,
    onRetry: () -> Unit,
    positionMs: Long,
    durationMs: Long,
    volumePct: Int,
    speed: Float?,
    onSpeed: (Float) -> Unit,
    onTogglePlay: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onSelectTrack: (Int) -> Unit,
    onVolDown: () -> Unit,
    onVolUp: () -> Unit,
    /** Which controls this profile gets; play/pause, the title and the error row always show. */
    layout: PlayerLayout = STANDARD_PLAYER_LAYOUT,
    repeatMode: Int = Player.REPEAT_MODE_OFF,
    onRepeat: () -> Unit = {},
    /** False while this card is not the one loaded: its repeat button shows but does nothing. */
    repeatEnabled: Boolean = true,
    /** Ends playback and leaves the player; no button without it. */
    onStop: (() -> Unit)? = null,
) {
    val big = layout.large
    val activeTrack = card.tracks.getOrNull(activeTrackIdx)

    val listState = rememberLazyListState()
    val farDown by remember { derivedStateOf { listState.firstVisibleItemIndex >= 8 } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val split = useSplitPlayer(maxWidth.value.toInt(), maxHeight.value.toInt())
        val controls: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Casting.device?.let { CastingBanner(palette, it) }
                PlayerControlsCard(
                    card, activeTrack, palette, layout, loading, failed, onRetry, isPlaying, positionMs, durationMs,
                    volumePct, speed, onSpeed, onTogglePlay, onPrev, onNext, onSeek, onVolDown, onVolUp,
                    repeatMode, onRepeat, repeatEnabled,
                )
            }
        }
        if (split) {
            // Wide and short, or a tablet: artwork on the left, everything to play and the track list on the right.
            val paneHeight = maxHeight - 32.dp
            Row(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(Modifier.weight(0.42f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                    PlayerArtworkPanel(card, activeTrack, palette, layout, Modifier.heightIn(min = paneHeight), centered = true, onStop = onStop)
                }
                Box(Modifier.weight(0.58f).fillMaxHeight()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        item { controls() }
                        if (layout.showTrackList) itemsIndexed(card.tracks) { idx, trk ->
                            PlayerTrackRow(card, trk, idx == activeTrackIdx, isPlaying, palette) { onSelectTrack(idx) }
                        }
                    }
                    BackToTop(farDown, palette) { listState.animateScrollToItem(0) }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item { PlayerArtworkPanel(card, activeTrack, palette, layout, Modifier, onStop = onStop) }
                item { controls() }
                if (layout.showTrackList) itemsIndexed(card.tracks) { idx, trk ->
                    PlayerTrackRow(card, trk, idx == activeTrackIdx, isPlaying, palette) { onSelectTrack(idx) }
                }
            }
            BackToTop(farDown, palette) { listState.animateScrollToItem(0) }
        }
    }
}

/** The light muted tone for text and icons on the artwork panel, which stays dark in every theme. */
internal val PanelMuted = Color(0xFFA6A0B5)

@Composable
internal fun PlayerArtworkPanel(
    card: LanternCard,
    activeTrack: LanternTrack?,
    palette: LanternPalette,
    layout: PlayerLayout,
    modifier: Modifier,
    centered: Boolean = false,
    onStop: (() -> Unit)? = null,
) {
    val big = layout.large
    Box {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(palette.pixelBg)
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = if (centered) Arrangement.spacedBy(12.dp, Alignment.CenterVertically) else Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = card.title,
                color = Color.White,
                fontSize = if (big) 32.sp else 22.sp,
                lineHeight = if (big) 38.sp else TextUnit.Unspecified,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center,
                // Clear of the button in the corner.
                modifier = if (onStop != null) Modifier.padding(horizontal = 32.dp) else Modifier,
            )
            Text(
                text = "TRACK ${String.format("%02d", activeTrack?.num ?: 1)}",
                color = PanelMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
            if (layout.showSleep) {
                if (SleepTimer.choice != SleepTimer.OFF) {
                    Text(SleepTimer.status(), color = palette.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                SleepMenuChip(palette, idleTint = PanelMuted)
            }
            if (layout.showTrackIcon) {
                CoverImage(
                    model = activeTrack?.iconUrl ?: card.displayCoverUrl(),
                    title = card.title,
                    palette = palette,
                    contentDescription = null,
                    filterQuality = FilterQuality.None,
                    modifier = Modifier.padding(vertical = 12.dp).size(80.dp),
                )
            }
        }
        if (onStop != null) IconButton(onClick = onStop, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(48.dp)) {
            Icon(Icons.Default.Close, contentDescription = "Stop and close", tint = PanelMuted)
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun PlayerControlsCard(
    card: LanternCard,
    activeTrack: LanternTrack?,
    palette: LanternPalette,
    layout: PlayerLayout,
    loading: Boolean,
    failed: Boolean,
    onRetry: () -> Unit,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    volumePct: Int,
    speed: Float?,
    onSpeed: (Float) -> Unit,
    onTogglePlay: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onVolDown: () -> Unit,
    onVolUp: () -> Unit,
    repeatMode: Int,
    onRepeat: () -> Unit,
    repeatEnabled: Boolean,
) {
    val big = layout.large
    Card(
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.alt),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = activeTrack?.title ?: card.title,
                color = palette.ink,
                fontSize = if (big) 26.sp else 20.sp,
                fontWeight = FontWeight.ExtraBold,
            )
            val maxFloat = durationMs.coerceAtLeast(1000L).toFloat()
            if (layout.showScrubber) {
                var dragValue by remember { mutableStateOf<Float?>(null) }
                if (layout.canSeek) {
                    Slider(
                        value = (dragValue ?: positionMs.toFloat()).coerceIn(0f, maxFloat),
                        onValueChange = { dragValue = it },
                        onValueChangeFinished = {
                            dragValue?.let { onSeek(it.toLong()) }
                            dragValue = null
                        },
                        valueRange = 0f..maxFloat,
                        colors = SliderDefaults.colors(inactiveTrackColor = palette.alt),
                        thumb = {
                            SliderDefaults.Thumb(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                thumbSize = androidx.compose.ui.unit.DpSize(22.dp, 22.dp),
                            )
                        },
                        modifier = Modifier.semantics { contentDescription = "Seek position" },
                    )
                } else {
                    // Read-only progress: nothing to drag, so a stray touch cannot skip.
                    LinearProgressIndicator(
                        progress = { (positionMs.toFloat() / maxFloat).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp)
                            .height(10.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .semantics { contentDescription = "Progress ${formatMs(positionMs)} of ${formatMs(durationMs)}" },
                        color = palette.accent,
                        trackColor = palette.alt,
                        drawStopIndicator = {},
                        gapSize = 0.dp,
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatMs(positionMs), fontSize = 12.sp, color = palette.muted)
                    Text(formatMs(durationMs), fontSize = 12.sp, color = palette.muted)
                }
            }

            // Oversized Kid Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (layout.showPrevNext) FilledTonalButton(
                    onClick = onPrev,
                    shape = RoundedCornerShape(18.dp),
                    modifier = if (big) Modifier.height(120.dp).width(104.dp) else Modifier.height(60.dp).width(96.dp),
                    contentPadding = PaddingValues(if (big) 8.dp else 16.dp),
                ) {
                    Icon(Icons.Default.SkipPrevious, contentDescription = "Previous track", modifier = Modifier.size(if (big) 64.dp else 32.dp))
                }

                Button(
                    onClick = onTogglePlay,
                    shape = CircleShape,
                    modifier = Modifier.size(if (big) 140.dp else 82.dp),
                ) {
                    if (loading) {
                        LoadingSpinner(palette, size = if (big) 64 else 36)
                    } else {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(if (big) 80.dp else 42.dp),
                        )
                    }
                }

                if (layout.showPrevNext) FilledTonalButton(
                    onClick = onNext,
                    shape = RoundedCornerShape(18.dp),
                    modifier = if (big) Modifier.height(120.dp).width(104.dp) else Modifier.height(60.dp).width(96.dp),
                    contentPadding = PaddingValues(if (big) 8.dp else 16.dp),
                ) {
                    Icon(Icons.Default.SkipNext, contentDescription = "Next track", modifier = Modifier.size(if (big) 64.dp else 32.dp))
                }
            }

            if (failed) PlaybackErrorRow(palette, onRetry = onRetry, modifier = Modifier.fillMaxWidth())

            // Repeat: off, the whole card, one track. Also shows (to turn it off) while repeat is on, whatever the layout says.
            if (showRepeatButton(layout.showRepeat, repeatMode)) FilledTonalButton(
                onClick = onRepeat,
                enabled = repeatEnabled,
                shape = RoundedCornerShape(12.dp),
                colors = if (repeatMode == Player.REPEAT_MODE_OFF) ButtonDefaults.filledTonalButtonColors()
                else ButtonDefaults.filledTonalButtonColors(containerColor = palette.accentFill, contentColor = palette.onAccent),
                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = repeatDescription(repeatMode) },
            ) {
                Icon(
                    if (repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(repeatLabel(repeatMode), fontWeight = FontWeight.Bold, modifier = Modifier.clearAndSetSemantics {})
            }

            // Simple Kid Volume Bar
            if (layout.showVolume) Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.alt)
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FilledTonalButton(
                    onClick = onVolDown,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Volume down" },
                ) {
                    Text("Vol −", fontWeight = FontWeight.Bold)
                }
                LinearProgressIndicator(
                    progress = { volumePct / 100f },
                    modifier = Modifier
                        .weight(1f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .semantics { contentDescription = "Volume $volumePct percent" },
                )
                Text("$volumePct%", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                FilledTonalButton(
                    onClick = onVolUp,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Volume up" },
                ) {
                    Text("Vol +", fontWeight = FontWeight.Bold)
                }
            }

            // Speed, Stories books only
            if (speed != null && layout.showSpeed) {
                var speedMenu by remember { mutableStateOf(false) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.alt)
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Speed", color = palette.ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Box {
                        FilledTonalButton(
                            onClick = { speedMenu = true },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Playback speed ${formatSpeed(speed)}" },
                        ) {
                            Text(formatSpeed(speed), fontWeight = FontWeight.Bold)
                        }
                        if (speedMenu) {
                            val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
                            LanternPopupCard(palette, remember(gap) { SleepMenuPosition(gap) }, onDismiss = { speedMenu = false }, width = 300.dp) {
                                Text(
                                    "Playback speed",
                                    color = palette.ink,
                                    fontFamily = HeadingFont,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 18.sp,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                                )
                                SpeedControl(speed, palette, onSpeed, Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlayerTrackRow(card: LanternCard, trk: LanternTrack, active: Boolean, isPlaying: Boolean, palette: LanternPalette, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) palette.activeTrackBg else palette.alt)
            .clickable(onClickLabel = "Play track ${trk.num}") { onClick() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (active) {
            Icon(
                imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = null,
                tint = palette.accentInk,
                modifier = Modifier.width(24.dp),
            )
        } else {
            Text(
                text = String.format("%02d", trk.num),
                fontWeight = FontWeight.Bold,
                color = palette.muted,
                modifier = Modifier.width(24.dp),
                textAlign = TextAlign.Center,
            )
        }
        Box(
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(palette.pixelBg),
            contentAlignment = Alignment.Center,
        ) {
            AsyncImage(
                model = trk.iconUrl ?: card.coverUrl,
                contentDescription = null,
                filterQuality = FilterQuality.None,
                modifier = Modifier.size(28.dp),
            )
        }
        Text(
            text = trk.title,
            color = palette.ink,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = formatMs((trk.duration * 1000).toLong()),
            fontSize = 12.sp,
            color = if (active) palette.accentInk else palette.muted,
        )
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    return "${totalSec / 60}:${String.format("%02d", totalSec % 60)}"
}
