package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.delay

/**
 * Full-screen "Time to rest" view for a kid who may not listen right now (web `RestScreen.tsx`).
 * [onCheck] asks the server again; it runs when the closing time passes, so listening opens by itself.
 * The same screen serves phone and TV: [tv] makes the type bigger and the button focus-visible.
 */
@Composable
fun RestScreen(
    rest: Rest,
    palette: LanternPalette,
    onCheck: suspend () -> Unit,
    grownUpLabel: String,
    onGrownUp: () -> Unit,
    modifier: Modifier = Modifier,
    tv: Boolean = false,
) {
    val copy = restCopy(rest)
    LaunchedEffect(rest) {
        while (true) {
            delay(nextRestCheckMs(rest))
            onCheck()
        }
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            // Nothing underneath can be tapped while resting.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(32.dp)
            .semantics { liveRegion = LiveRegionMode.Assertive },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("🌙", fontSize = if (tv) 96.sp else 72.sp)
        Spacer(Modifier.size(16.dp))
        Text(
            copy.title,
            color = palette.ink,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = if (tv) 48.sp else 32.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(12.dp))
        Text(
            copy.message,
            color = palette.muted,
            fontSize = if (tv) 26.sp else 18.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(32.dp))
        var focused by remember { mutableStateOf(false) }
        TextButton(
            onClick = onGrownUp,
            modifier = Modifier
                .onFocusChanged { focused = it.isFocused }
                .border(if (focused) 3.dp else 0.dp, if (focused) palette.accent else Color.Transparent, RoundedCornerShape(12.dp)),
        ) {
            Text(grownUpLabel, color = palette.accentInk, fontWeight = FontWeight.Bold, fontSize = if (tv) 22.sp else 16.sp)
        }
    }
}

/** "This story didn't load. Try again?" with a Retry button (web `PlayerView`). */
@Composable
fun PlaybackErrorRow(
    palette: LanternPalette,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    Row(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            STORY_LOAD_ERROR,
            color = palette.dangerInk,
            fontWeight = FontWeight.Bold,
            fontSize = if (compact) 12.sp else 15.sp,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (compact) {
            TextButton(onClick = onRetry) { Text("Retry", color = palette.accentInk, fontWeight = FontWeight.Bold) }
        } else {
            Button(onClick = onRetry) { Text("Retry", fontWeight = FontWeight.Bold) }
        }
    }
}

/** Small spinner shown while a story is loading or buffering. */
@Composable
fun LoadingSpinner(palette: LanternPalette, size: Int = 24, modifier: Modifier = Modifier) {
    CircularProgressIndicator(
        modifier = modifier.size(size.dp).semantics { contentDescription = "Loading" },
        color = palette.accent,
        strokeWidth = 3.dp,
    )
}

/**
 * A kid's refused stream comes back from the server as 403 `{"detail":"rest", ...}`. When the error still
 * carries that response (same process, not sent over a MediaController) this reads the rest from it.
 */
@androidx.annotation.OptIn(UnstableApi::class)
fun restFromPlaybackError(error: PlaybackException): Rest? {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is HttpDataSource.InvalidResponseCodeException && cause.responseCode == 403) {
            return parseRestBody(String(cause.responseBody, Charsets.UTF_8))
        }
        cause = cause.cause
    }
    return null
}

/**
 * Tracks loading and failure for the player. A MediaController only receives the error code and message
 * (the HTTP body is lost across the session), so on any error [onError] should ask the server whether this
 * account is resting before showing the load error.
 */
fun playbackProblemListener(
    onLoading: (Boolean) -> Unit,
    onHealthy: () -> Unit,
    onError: (PlaybackException) -> Unit,
): Player.Listener = object : Player.Listener {
    override fun onPlaybackStateChanged(playbackState: Int) {
        onLoading(playbackState == Player.STATE_BUFFERING)
        if (playbackState == Player.STATE_READY) onHealthy()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) onHealthy()
    }

    override fun onPlayerError(error: PlaybackException) {
        onLoading(false)
        onError(error)
    }
}
