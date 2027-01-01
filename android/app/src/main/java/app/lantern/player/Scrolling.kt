package app.lantern.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import android.provider.Settings
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** The system's "Remove animations" sets the animator duration scale to 0; any other value lets things move. */
fun marqueeAllowed(animatorDurationScale: Float): Boolean = animatorDurationScale != 0f

@Composable
private fun marqueeOn(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember(resolver) { marqueeAllowed(Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)) }
}

/**
 * Scrolls a one-line title that doesn't fit, over and over. Short ones stay still. Stays still too when the system's
 * "Remove animations" is on: give the text [scrollOverflow] so the cut-off end shows an ellipsis instead.
 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.scrollIfLong(): Modifier = if (marqueeOn()) basicMarquee(iterations = Int.MAX_VALUE) else this

/** The overflow for a text that uses [scrollIfLong]: clipped while it scrolls, an ellipsis when it cannot. */
@Composable
fun scrollOverflow(): TextOverflow = if (marqueeOn()) TextOverflow.Clip else TextOverflow.Ellipsis

/** A button in the bottom corner of a long list, shown once it has been scrolled a long way. */
@Composable
fun BoxScope.BackToTop(visible: Boolean, palette: LanternPalette, scrollToTop: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
    ) {
        SmallFloatingActionButton(
            onClick = { scope.launch { scrollToTop() } },
            containerColor = palette.accent,
            contentColor = Color.White,
        ) {
            Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Back to top")
        }
    }
}
