package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

private const val ROW_LIMIT = 20

/** One row of the TV home; [key] is unique even when two titles are the same. */
private data class TvRow(val title: String, val cards: List<LanternCard>, val key: String = title)

private fun homeRows(cards: List<LanternCard>, ageRows: List<AgeRow>, picked: List<LanternCard>): List<TvRow> {
    val started = cards
        .filter { c -> c.progress?.let { !it.isFinished && (it.positionSec > 0 || it.trackNum > 1) } == true }
        .sortedByDescending { it.progress?.updatedAt }
    val upNext = cards.filter { it.inUpNext }.sortedBy { it.title.lowercase() }
    val added = cards.sortedByDescending { it.addedAt }.take(ROW_LIMIT)
    val played = cards.filter { it.totalListenSec > 0 }.sortedByDescending { it.totalListenSec }.take(ROW_LIMIT)
    val categories = cards
        .groupBy { it.category.lowercase().ifBlank { "more" } }
        .toSortedMap()
        .map { (name, list) -> name.replaceFirstChar { it.uppercase() } to list.sortedBy { it.title.lowercase() } }
    return (listOf("Continue listening" to started, "Up Next" to upNext, "Recently added" to added).map { TvRow(it.first, it.second) } +
        TvRow("Picked for you", picked, "picked:") +
        ageRows.map { TvRow("For ${it.name}", it.cards, "age:${it.childId}") } +
        (listOf("Most played" to played) + cards.byCollection() + categories).map { TvRow(it.first, it.second) })
        .filter { it.cards.isNotEmpty() }
        .distinctBy { it.key } // row titles are list keys, except the age rows, which are keyed by child
}

@Composable
fun TvHome(
    preferFocus: FocusRequester? = null,
    /** Book to put focus back on, e.g. after Back from its page. */
    restoreSlug: String? = null,
    cards: List<LanternCard>,
    palette: LanternPalette,
    searching: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    onOpen: (LanternCard) -> Unit,
    /** A curated child sees one row, in the order the parent chose. */
    curated: Boolean = false,
    /** An adult's "For <name>" rows. */
    ageRows: List<AgeRow> = emptyList(),
    /** A child's own "Picked for you" books. */
    picked: List<LanternCard> = emptyList(),
) {
    val q = query.trim().lowercase()
    val rows = remember(cards, searching, q, curated, ageRows, picked) {
        if (curated) {
            listOf(TvRow("My shelf", shelfList(cards, curated = true))).filter { it.cards.isNotEmpty() }
        } else if (searching && q.isNotEmpty()) {
            listOf(TvRow("Results", cards.filter { it.title.lowercase().contains(q) || it.author.lowercase().contains(q) || it.collections.any { n -> n.lowercase().contains(q) } }
                .sortedBy { it.title.lowercase() }))
        } else {
            homeRows(cards, ageRows, picked)
        }
    }
    // The field only exists after "Search" is pressed, so the keyboard never opens by itself.
    val searchFocus = remember { FocusRequester() }
    val firstCard = remember { FocusRequester() }
    LaunchedEffect(searching) { if (searching) runCatching { searchFocus.requestFocus() } }
    // Row and column of the book to land on, if it is still in the lists.
    val target = remember(rows, restoreSlug) {
        restoreSlug?.let { slug ->
            rows.indexOfFirst { r -> r.cards.any { it.slug == slug } }.takeIf { it >= 0 }?.let { r ->
                r to rows[r].cards.indexOfFirst { it.slug == slug }
            }
        }
    }
    val columnState = rememberLazyListState(initialFirstVisibleItemIndex = target?.first ?: 0)
    LaunchedEffect(cards.isNotEmpty()) {
        if (!searching && cards.isNotEmpty()) runCatching { (if (target != null) firstCard else preferFocus ?: firstCard).requestFocus() }
    }

    Column {
        if (searching) {
            OutlinedTextField(
                value = query,
                onValueChange = onQuery,
                placeholder = { Text("Search cards...") },
                singleLine = true,
                modifier = Modifier.width(360.dp).focusRequester(searchFocus),
            )
        }
        if (curated && rows.isEmpty()) {
            Text("No stories yet. Ask a parent to add some.", color = palette.muted, fontSize = 22.sp)
        }
        LazyColumn(state = columnState, verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
            itemsIndexed(rows, key = { _, row -> row.key }) { rowIndex, (title, list) ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, color = palette.ink, fontSize = 24.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
                    if (list.isEmpty()) Text("Nothing found", color = palette.muted)
                    val rowState = rememberLazyListState(initialFirstVisibleItemIndex = if (target?.first == rowIndex) target.second else 0)
                    LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        items(list, key = { it.slug }) { card ->
                            val first = if (target != null) rowIndex == target.first && card.slug == list[target.second].slug
                            else rowIndex == 0 && card.slug == list.first().slug
                            TvCard(card, palette, if (first) Modifier.focusRequester(firstCard) else Modifier, showProgress = title == "Continue listening") { onOpen(card) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvCard(card: LanternCard, palette: LanternPalette, modifier: Modifier, showProgress: Boolean = false, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .width(160.dp)
            .tvFocusRing(focused, palette, shape)
            .clip(shape)
            .background(palette.surface)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(onClick = onClick)
            .padding(8.dp),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            CoverImage(
                model = card.displayCoverUrl(),
                title = card.title,
                palette = palette,
                contentDescription = card.title,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().aspectRatio(638f / 1011f).clip(RoundedCornerShape(10.dp)),
            )
            if (showProgress) {
                ProgressRing(card, palette, Modifier.align(Alignment.TopEnd).padding(6.dp), ringSize = 40.dp, fontSize = 11.sp)
            }
        }
        // Category chip in its web colour, then the language tags.
        val colors = palette.categoryColors(card.category)
        Row(
            modifier = Modifier.padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Pill(categoryLabel(card.category), colors.bg, colors.ink, modifier = Modifier.weight(1f, fill = false), fontSize = 13.sp)
            card.languageTags().forEach { tag ->
                Pill(tag, palette.alt, palette.ink, border = palette.border, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(6.dp))
        // A long title scrolls while its card is selected.
        Text(
            card.title,
            color = palette.ink,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 17.sp,
            maxLines = 1,
            overflow = if (focused) scrollOverflow() else TextOverflow.Ellipsis,
            modifier = if (focused) Modifier.scrollIfLong() else Modifier,
        )
        Text(card.author, color = palette.muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (showProgress) {
            Spacer(Modifier.height(6.dp))
            ListenProgressBar(card, palette, 13.sp)
        }
    }
}
