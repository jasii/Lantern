package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player

/** How big the sample is next to the real player. */
private const val PREVIEW_SCALE = 0.55f

private fun sampleCard(icon: String) = LanternCard(
    slug = "layout-preview", archiveName = "", archiveSize = 0L, title = "The Sleepy Fox", author = "", cardId = "",
    // Stories are the cards with a speed control.
    category = "stories", languages = "", description = "", coverUrl = null,
    tracks = listOf("Into the woods", "The old oak", "Home again").mapIndexed { i, title ->
        LanternTrack(num = i + 1, title = title, duration = 184.0 + i * 37, iconUrl = icon, audioUrl = "")
    },
)

/** The real player's controls in small, as [layout] would show them. Only a picture: nothing in it can be pressed or read out. */
@Composable
internal fun PlayerPreview(layout: PlayerLayout, palette: LanternPalette) {
    val context = LocalContext.current
    val card = remember { sampleCard("android.resource://${context.packageName}/${R.drawable.preview_moon}") }
    val playing = card.tracks[1]
    val density = LocalDensity.current
    Column(modifier = Modifier.clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Preview", color = palette.muted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Box(
            Modifier.widthIn(max = 360.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(palette.bg)
                .border(1.dp, palette.border, RoundedCornerShape(16.dp)),
        ) {
            CompositionLocalProvider(LocalDensity provides Density(density.density * PREVIEW_SCALE, density.fontScale)) {
                Column(
                    modifier = Modifier.focusProperties { canFocus = false }.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    PlayerArtworkPanel(card, playing, palette, layout, Modifier)
                    PlayerControlsCard(
                        card, playing, palette, layout, loading = false, failed = false, onRetry = {}, isPlaying = true,
                        positionMs = 84_000L, durationMs = (playing.duration * 1000).toLong(), volumePct = 70, speed = 1f,
                        onSpeed = {}, onTogglePlay = {}, onPrev = {}, onNext = {}, onSeek = {}, onVolDown = {}, onVolUp = {},
                        repeatMode = Player.REPEAT_MODE_OFF, onRepeat = {}, repeatEnabled = true,
                    )
                    if (layout.showTrackList) card.tracks.forEach { t -> PlayerTrackRow(card, t, t == playing, true, palette) {} }
                }
            }
            // On top of it all, so a touch lands here and not on a sample button; the page still scrolls.
            Box(Modifier.matchParentSize().pointerInput(Unit) {})
        }
    }
}
