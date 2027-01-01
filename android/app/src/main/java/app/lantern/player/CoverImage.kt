package app.lantern.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

/** True when there is nothing to load an image from. */
fun noCoverModel(model: Any?): Boolean = model == null || (model is CharSequence && model.isBlank())

/** Whether a placeholder this size has room to also print the title under the mark. */
fun placeholderShowsTitle(width: Dp, height: Dp): Boolean = width >= 88.dp && height >= 110.dp

/**
 * A cover. A card without a picture, or one that fails to load, shows the lantern mark on a warm tint
 * (with the title when there is room) instead of an empty box. [modifier] sets the size and shape.
 */
@Composable
fun CoverImage(
    model: Any?,
    title: String,
    palette: LanternPalette,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    filterQuality: FilterQuality = FilterQuality.Low,
    alpha: Float = 1f,
) {
    var failed by remember(model) { mutableStateOf(false) }
    if (noCoverModel(model) || failed) {
        CoverPlaceholder(title, palette, contentDescription, modifier)
        return
    }
    AsyncImage(
        model = model,
        contentDescription = contentDescription,
        contentScale = contentScale,
        filterQuality = filterQuality,
        alpha = alpha,
        onError = { failed = true },
        modifier = modifier,
    )
}

/** The stand-in for a missing cover; fills whatever size it is given. */
@Composable
fun CoverPlaceholder(title: String, palette: LanternPalette, contentDescription: String?, modifier: Modifier = Modifier) {
    BoxWithConstraints(
        modifier = modifier
            .background(palette.alt)
            .let { m -> if (contentDescription != null) m.semantics { this.contentDescription = contentDescription } else m },
        contentAlignment = Alignment.Center,
    ) {
        val side = minOf(maxWidth, maxHeight)
        val markSize = (side * 0.4f).coerceIn(14.dp, 72.dp)
        val withTitle = title.isNotBlank() && placeholderShowsTitle(maxWidth, maxHeight)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            modifier = Modifier.fillMaxSize().padding(if (withTitle) 8.dp else 0.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.lantern_logo),
                contentDescription = null,
                modifier = Modifier.size(markSize).clip(RoundedCornerShape(markSize * 0.22f)).alpha(0.9f),
            )
            if (withTitle) {
                Text(
                    title, color = palette.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
