package app.lantern.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Kid mode (web `Shelf`): big covers, one tap plays. No filters, pills, sizes or menus.
 * [playingSlug] is the card the player holds; tapping it again pauses or resumes.
 */
@Composable
fun KidShelf(
    cards: List<LanternCard>,
    palette: LanternPalette,
    playingSlug: String?,
    onTap: (LanternCard) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    /** A curated shelf keeps the order the parent chose instead of sorting. */
    curated: Boolean = false,
    /** "Picked for you", above the covers (see [pickedForYou]); no row when empty. */
    picked: List<LanternCard> = emptyList(),
    /** A tapped book still waiting to start. */
    loadingSlug: String? = null,
    refreshing: Boolean = false,
    /** Pull down to refresh; null (the TV) for none. */
    onRefresh: (() -> Unit)? = null,
) {
    val list = shelfList(cards, curated)
    if (list.isEmpty()) {
        PullRefreshBox(refreshing, onRefresh, palette, modifier.fillMaxSize()) {
            // A pull needs something that scrolls.
            val scroll = if (onRefresh != null) Modifier.verticalScroll(rememberScrollState()) else Modifier
            Box(modifier = Modifier.fillMaxSize().then(scroll).padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    "No stories yet. Ask a parent to add some.",
                    color = palette.muted,
                    fontSize = 18.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
        return
    }
    val gridState = rememberLazyGridState()
    // The row arrives above the covers: a shelf that was at the top stays at the top.
    LaunchedEffect(picked.isNotEmpty()) {
        if (picked.isNotEmpty() && gridState.firstVisibleItemIndex <= 3) gridState.scrollToItem(0)
    }
    PullRefreshBox(refreshing, onRefresh, palette, modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 150.dp),
            state = gridState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (picked.isNotEmpty()) {
                item(key = "row:heading", span = { GridItemSpan(maxLineSpan) }) { ShelfHeading("Picked for you", palette) }
                item(key = "row:picked", span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(picked, key = { it.slug }) { card ->
                            KidCard(card, palette, card.slug == playingSlug, Modifier.width(170.dp), onTap, card.slug == loadingSlug)
                        }
                    }
                }
                item(key = "row:all", span = { GridItemSpan(maxLineSpan) }) { ShelfHeading("All stories", palette) }
            }
            items(list, key = { it.slug }) { card ->
                KidCard(card, palette, card.slug == playingSlug, Modifier.fillMaxWidth(), onTap, card.slug == loadingSlug)
            }
        }
    }
}

@Composable
private fun ShelfHeading(text: String, palette: LanternPalette) {
    Text(
        text, color = palette.ink, fontSize = 22.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold,
        modifier = Modifier.semantics { heading() },
    )
}

/** The seed of the age rows: the same while browsing, new the next day even on a screen that is never closed. */
@Composable
fun rememberShuffleSeed(): String {
    var seed by remember { mutableStateOf(shuffleSeed()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            seed = shuffleSeed()
        }
    }
    return seed
}

@Composable
private fun KidCard(card: LanternCard, palette: LanternPalette, current: Boolean, modifier: Modifier, onTap: (LanternCard) -> Unit, loading: Boolean = false) {
    Card(
        colors = CardDefaults.cardColors(containerColor = if (current) palette.alt else palette.surface),
        border = BorderStroke(if (current) 3.dp else 1.dp, if (current) palette.accentFill else palette.alt),
        shape = RoundedCornerShape(22.dp),
        modifier = modifier
            .semantics(mergeDescendants = true) {
                contentDescription = "Play ${card.title}"
                role = Role.Button
                selected = current
            }
            .clickable { onTap(card) },
    ) {
        Column(modifier = Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth()) {
                CoverImage(
                    model = card.displayCoverUrl(),
                    title = card.title,
                    palette = palette,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(638f / 1011f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.alt),
                )
                SavedCoverBadge(card.slug, Modifier.align(Alignment.BottomEnd).padding(8.dp))
                if (loading) CircularProgressIndicator(color = palette.accent, modifier = Modifier.align(Alignment.Center))
            }
            Text(
                card.title,
                color = palette.ink,
                fontFamily = HeadingFont,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 19.sp,
                lineHeight = 22.sp,
                textAlign = TextAlign.Center,
                // Always two lines tall, so short and long titles make cards of the same height.
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

/**
 * Calls [onLong] once when the pointer stays down for [LONG_PRESS_MS] (web `createLongPress`).
 * Lifting or moving away early cancels it. [enabled] false makes it a no-op.
 */
@Composable
fun Modifier.holdToAsk(enabled: Boolean, onLong: () -> Unit): Modifier {
    val latest by rememberUpdatedState(onLong)
    if (!enabled) return this
    return pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var held = true
            withTimeoutOrNull(LONG_PRESS_MS) {
                waitForUpOrCancellation()
                held = false
            }
            if (held) {
                latest()
                waitForUpOrCancellation()
            }
        }
    }
}
