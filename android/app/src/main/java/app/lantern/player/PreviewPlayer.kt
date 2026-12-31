package app.lantern.player

import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.delay

/**
 * A plain player of this screen's own for listening before a decision. It is not the playback service or its
 * controller, so nothing here reaches play history, progress, resume, the notification or the widget.
 */
@OptIn(UnstableApi::class)
internal class PreviewPlayer(private val context: android.content.Context) {
    private var player: ExoPlayer? = null
    var key by mutableStateOf("")
        private set
    var playing by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set

    private fun create(): ExoPlayer {
        // The server may take a few seconds to unpack a track the first time.
        val source = DefaultMediaSourceFactory(context).setDataSourceFactory(MediaCaches.upstream(context, PREVIEW_READ_TIMEOUT_MS))
        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(source)
            // Asking for audio focus pauses the book that is playing.
            .setAudioAttributes(AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).setUsage(C.USAGE_MEDIA).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = read()
            override fun onPlayerError(error: PlaybackException) {
                failed = true
                loading = false
                playing = false
            }
        })
        return p
    }

    fun read() {
        val p = player ?: return
        playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playbackState != Player.STATE_IDLE
        loading = p.playWhenReady && p.playbackState == Player.STATE_BUFFERING
        positionMs = maxOf(0L, p.currentPosition)
        durationMs = if (p.duration == C.TIME_UNSET) 0L else p.duration
    }

    fun toggle(track: String, url: String) {
        val p = player ?: create().also { player = it }
        if (key == track && !failed) {
            if (playing) p.pause() else {
                if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
                p.play()
            }
        } else {
            start(p, track, url, 0L)
        }
        read()
    }

    /** Plays [track] from [ms], loading it first when another one is in. */
    fun playFrom(track: String, url: String, ms: Long) {
        val p = player ?: create().also { player = it }
        if (key == track && !failed) {
            p.seekTo(ms)
            p.play()
        } else {
            start(p, track, url, ms)
        }
        read()
    }

    private fun start(p: ExoPlayer, track: String, url: String, ms: Long) {
        key = track
        failed = false
        positionMs = ms
        durationMs = 0
        p.setMediaItem(MediaItem.fromUri(url), ms)
        p.prepare()
        p.play()
    }

    fun seek(ms: Long) {
        player?.seekTo(ms)
        read()
    }

    fun pause() {
        player?.pause()
    }

    fun release() {
        player?.release()
        player = null
        key = ""
        playing = false
        loading = false
        failed = false
    }
}

private const val PREVIEW_READ_TIMEOUT_MS = 60_000

/** Released when the screen goes away, which includes sign-out and locking the phone for a child. */
@Composable
internal fun rememberPreviewPlayer(): PreviewPlayer {
    val context = LocalContext.current.applicationContext
    val preview = remember { PreviewPlayer(context) }
    DisposableEffect(preview) { onDispose { preview.release() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { preview.pause() }
    LaunchedEffect(preview.playing) {
        while (preview.playing) {
            preview.read()
            delay(500)
        }
    }
    return preview
}

/**
 * Where the loaded track is: a seek bar and the time, or that it would not play. [seconds] is used until the player knows.
 * With two or more [sections] the bar is cut into them and the one the thumb is in is named.
 */
@Composable
internal fun PreviewPosition(preview: PreviewPlayer, name: String, seconds: Double, palette: LanternPalette, sections: List<Mark> = emptyList()) {
    if (preview.failed) {
        Text("Couldn't play this track. Tap play to try again.", color = palette.dangerInk, fontSize = 13.sp)
        return
    }
    val duration = if (preview.durationMs > 0) preview.durationMs else (seconds * 1000).toLong()
    var dragging by remember { mutableStateOf<Float?>(null) }
    val value = dragging ?: preview.positionMs.coerceIn(0L, maxOf(0L, duration)).toFloat()
    val range = 0f..maxOf(1L, duration).toFloat()
    val time = "${playerClock(dragging?.toLong() ?: preview.positionMs)} / ${playerClock(duration)}"
    val onDrag = { it: Float -> dragging = it }
    val onDragEnd = { dragging?.let { preview.seek(it.toLong()) }; dragging = null }
    if (sections.size < 2) {
        Slider(
            value = value,
            onValueChange = onDrag,
            onValueChangeFinished = onDragEnd,
            valueRange = range,
            modifier = Modifier.semantics { contentDescription = "Position in $name" },
        )
    } else {
        val starts = sections.map { it.start }
        val index = sectionAt(starts, (dragging?.toLong() ?: preview.positionMs) / 1000.0)
        val title = sections[index].title.ifBlank { "Part ${index + 1}" }
        SectionSlider(
            value, onDrag, onDragEnd, range, starts, duration / 1000.0, palette,
            Modifier.semantics {
                contentDescription = "Position in $name"
                stateDescription = "$title, ${playerClock(dragging?.toLong() ?: preview.positionMs)} of ${playerClock(duration)}"
            },
        )
        Text(title, color = palette.ink, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Text(time, color = palette.muted, fontSize = 12.sp)
}

/** A seek bar whose track looks like the default one, cut where each section starts. */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SectionSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    starts: List<Double>,
    seconds: Double,
    palette: LanternPalette,
    modifier: Modifier,
) {
    // The default colour behind the thumb is too close to the page's for the cuts to show.
    val colors = SliderDefaults.colors(inactiveTrackColor = palette.meterTrack)
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        modifier = modifier,
        track = { state ->
            // This slot spans the travel of the thumb's centre, so a time is at the same share of its width.
            val span = state.valueRange.endInclusive - state.valueRange.start
            val fraction = if (span > 0) ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f) else 0f
            Canvas(Modifier.fillMaxWidth().height(16.dp)) {
                val thumb = size.width * fraction
                // Half the thumb's width and the gap the default track leaves beside it.
                val clear = 8.dp.toPx()
                val halfCut = 1.dp.toPx()
                val outer = CornerRadius(8.dp.toPx())
                val inner = CornerRadius(2.dp.toPx())

                fun piece(from: Float, to: Float, color: Color) {
                    if (to <= from) return
                    val left = if (from <= 0f) outer else inner
                    val right = if (to >= size.width) outer else inner
                    val shape = RoundRect(Rect(from, 0f, to, size.height), topLeft = left, topRight = right, bottomRight = right, bottomLeft = left)
                    drawPath(Path().apply { addRoundRect(shape) }, color)
                }

                val cuts = sectionCuts(starts, seconds, size.width, 6.dp.toPx())
                scale(scaleX = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, scaleY = 1f) {
                    for (i in 0..cuts.size) {
                        val from = if (i == 0) 0f else cuts[i - 1] + halfCut
                        val to = if (i == cuts.size) size.width else cuts[i] - halfCut
                        piece(from, minOf(to, thumb - clear), colors.activeTrackColor)
                        piece(maxOf(from, thumb + clear), to, colors.inactiveTrackColor)
                    }
                }
            }
        },
    )
}
