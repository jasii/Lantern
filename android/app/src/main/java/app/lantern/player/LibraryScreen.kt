package app.lantern.player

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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.clearAndSetSemantics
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
import kotlinx.coroutines.launch
import java.util.UUID

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryGridScreen(
    cards: List<LanternCard>,
    palette: LanternPalette,
    showRows: Boolean = false,
    /** "For <name>" rows, after Recently added. */
    ageRows: List<AgeRow> = emptyList(),
    error: String?,
    onRefresh: () -> Unit,
    onOpenCard: (LanternCard) -> Unit,
    onPlayCard: (LanternCard) -> Unit,
    onToggleUpNext: (LanternCard) -> Unit,
    onMarkFinished: (LanternCard) -> Unit,
    onClearProgress: (LanternCard) -> Unit,
    parent: Boolean = false,
    /** Server admin outside the parent lock: the card sheet offers Edit details. */
    api: LanternApi? = null,
    canEdit: Boolean = false,
    onSessionExpired: () -> Unit = {},
    onCardEdited: (LanternCard) -> Unit = {},
    /** Kept by the caller so the scroll position survives rotation and a visit to a card. */
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState = rememberLazyGridState(),
    /** Short windows: the toolbar scrolls away with the grid as its first item. */
    header: (@Composable () -> Unit)? = null,
    refreshing: Boolean = false,
    /** Pull down to refresh; null for none. */
    onPull: (() -> Unit)? = null,
    /** Children with a curated shelf: empty for no shelf button. */
    curated: List<CuratedChild> = emptyList(),
    onToggleShelf: (LanternCard, String) -> Unit = { _, _ -> },
) {
    var menuCard by remember { mutableStateOf<LanternCard?>(null) }
    var detailsCard by remember { mutableStateOf<LanternCard?>(null) }
    // Hosted here, not in the menu or the sheet, so closing either does not end it.
    var linkingCard by remember { mutableStateOf<LanternCard?>(null) }
    val nfcContext = androidx.compose.ui.platform.LocalContext.current
    val hasNfc = remember { nfcAdapter(nfcContext) != null }
    // The book whose "which child?" list is open from the options or the details.
    var shelfCard by remember { mutableStateOf<LanternCard?>(null) }
    // Tiles get the same two objects every time, so a changed shelf redraws only the tiles it shows on.
    val shelfChildren = rememberUpdatedState(curated)
    val latestToggle by rememberUpdatedState(onToggleShelf)
    val toggleShelf = remember { { card: LanternCard, childId: String -> latestToggle(card, childId) } }
    /** From the options or details: the only child's shelf at once, else ask which child. */
    fun pickShelf(card: LanternCard) {
        val only = curated.singleOrNull()
        if (only != null) toggleShelf(card, only.id) else shelfCard = card
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (error != null) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Couldn't load the library. $error",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRefresh, modifier = Modifier.heightIn(min = 48.dp)) { Text("Try again", fontWeight = FontWeight.Bold) }
                }
            }
        }
        // With the home rows each of the first items is a whole row, so fewer of them count as far.
        val farDown by remember(showRows) { derivedStateOf { gridState.firstVisibleItemIndex >= if (showRows) 3 else 8 } }
        PullRefreshBox(refreshing, onPull, palette, Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Adaptive(minSize = 160.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            if (header != null) item(key = "header", span = { GridItemSpan(maxLineSpan) }) { header() }
            if (showRows) {
                // Key, title, cards. Two children may share a name, so their rows are keyed by id.
                val rows = (listOf(
                    "Continue listening" to continueListening(cards),
                    "Up Next" to upNextCards(cards),
                    "Recently added" to (if (showRecentlyAdded(cards.size)) cards.sortedByDescending { it.addedAt }.take(20) else emptyList()),
                ).map { Triple(it.first, it.first, it.second) } + ageRows.map { Triple("age:${it.childId}", "For ${it.name}", it.cards) })
                    .filter { it.third.isNotEmpty() }
                rows.forEach { (key, title, list) ->
                    item(key = "row-$key", span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(title, color = palette.ink, fontSize = 19.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                items(list, key = { it.slug }) { card ->
                                    LibraryCardTile(
                                        card, palette, Modifier.width(150.dp), onOpenCard,
                                        showProgress = title == "Continue listening",
                                        onToggleUpNext = onToggleUpNext,
                                        onDetails = { detailsCard = it },
                                        shelfLabel = shelfButtonLabel(curated, card.slug),
                                        onShelf = onAnyShelf(curated, card.slug),
                                        shelfChildren = shelfChildren,
                                        onToggleShelf = toggleShelf,
                                    ) { menuCard = it }
                                }
                            }
                        }
                    }
                }
                item(key = "row-all", span = { GridItemSpan(maxLineSpan) }) {
                    Text("All cards", color = palette.ink, fontSize = 19.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
                }
            }
            items(cards, key = { it.slug }) { card ->
                LibraryCardTile(
                    card, palette, Modifier.fillMaxWidth(), onOpenCard,
                    onToggleUpNext = onToggleUpNext,
                    onDetails = { detailsCard = it },
                    shelfLabel = shelfButtonLabel(curated, card.slug),
                    onShelf = onAnyShelf(curated, card.slug),
                    shelfChildren = shelfChildren,
                    onToggleShelf = toggleShelf,
                ) { menuCard = it }
            }
        }
        BackToTop(farDown, palette) { gridState.animateScrollToItem(0) }
        }
    }

    detailsCard?.let { target ->
        CardDetailsSheet(
            // The tile may change while the sheet is open (Up Next), so show the latest copy.
            listed = cards.firstOrNull { it.slug == target.slug } ?: target,
            palette = palette,
            parent = parent,
            onPlay = { onPlayCard(target) },
            onToggleUpNext = { onToggleUpNext(target) },
            onDismiss = { detailsCard = null },
            api = api,
            canEdit = canEdit,
            onSessionExpired = onSessionExpired,
            onEdited = onCardEdited,
            shelfLabel = shelfButtonLabel(curated, target.slug),
            onShelf = onAnyShelf(curated, target.slug),
            onShelfClick = { pickShelf(target) },
        )
    }

    shelfCard?.let { target ->
        if (curated.isNotEmpty()) {
            CuratedShelfDialog(target, curated, onPick = { toggleShelf(target, it) }, onDismiss = { shelfCard = null })
        }
    }

    // The parent lock turning on closes it for good: unlocking does not bring it back.
    val canLinkNfc = showNfcLinkButton(parent, hasNfc)
    LaunchedEffect(canLinkNfc) { if (!canLinkNfc) linkingCard = null }
    linkingCard?.let { target ->
        if (canLinkNfc) {
            NfcLinkCardDialog(target, api, palette, onDismiss = { linkingCard = null }, onSessionExpired = onSessionExpired)
        }
    }

    val target = menuCard
    if (target != null) {
        AlertDialog(
            onDismissRequest = { menuCard = null },
            title = {
                Column {
                    Text(target.title, fontWeight = FontWeight.ExtraBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (target.author.isNotBlank()) {
                        Text(target.author, fontSize = 13.sp, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(
                        onClick = {
                            menuCard = null
                            onPlayCard(target)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(10.dp))
                        Text(if (target.isInProgress()) "Resume" else "Play", modifier = Modifier.weight(1f))
                    }
                    TextButton(
                        onClick = {
                            menuCard = null
                            detailsCard = target
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Info, contentDescription = null)
                        Spacer(Modifier.width(10.dp))
                        Text("Details", modifier = Modifier.weight(1f))
                    }
                    if (canLinkNfc) {
                        TextButton(
                            onClick = {
                                menuCard = null
                                linkingCard = target
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.Nfc, contentDescription = null)
                            Spacer(Modifier.width(10.dp))
                            Text(NFC_LINK_BUTTON_LABEL, modifier = Modifier.weight(1f))
                        }
                    }
                    DownloadButton(target, Modifier.fillMaxWidth())
                    TextButton(
                        onClick = {
                            menuCard = null
                            onToggleUpNext(target)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            if (target.inUpNext) Icons.Default.BookmarkRemove else Icons.Default.BookmarkAdd,
                            contentDescription = null,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            upNextLabel(target),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    shelfButtonLabel(curated, target.slug)?.let { label ->
                        TextButton(
                            onClick = {
                                menuCard = null
                                pickShelf(target)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                if (onAnyShelf(curated, target.slug)) Icons.Default.LibraryAddCheck else Icons.Default.LibraryAdd,
                                contentDescription = null,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(label, modifier = Modifier.weight(1f))
                        }
                    }
                    if (target.progress?.isFinished != true) {
                        TextButton(
                            onClick = {
                                menuCard = null
                                onMarkFinished(target)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.CheckCircleOutline, contentDescription = null)
                            Spacer(Modifier.width(10.dp))
                            Text("Mark as Listened", modifier = Modifier.weight(1f))
                        }
                    }
                    if (target.progress != null) {
                        TextButton(
                            onClick = {
                                menuCard = null
                                onClearProgress(target)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.RestartAlt, contentDescription = null)
                            Spacer(Modifier.width(10.dp))
                            Text("Clear Listening Progress", modifier = Modifier.weight(1f))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { menuCard = null }) { Text("Close") }
            },
        )
    }
}

@Composable
fun CollectionGrid(
    cards: List<LanternCard>,
    query: String,
    palette: LanternPalette,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState = rememberLazyGridState(),
    header: (@Composable () -> Unit)? = null,
    refreshing: Boolean = false,
    onPull: (() -> Unit)? = null,
    onOpen: (String) -> Unit,
) {
    val groups = remember(cards, query) {
        val q = query.trim().lowercase()
        val all = cards.byCollection()
        // Searching "marvel" should not also list every other collection those cards are in.
        all.filter { q.isNotEmpty() && it.first.lowercase().contains(q) }.ifEmpty { all }
    }
    val farDown by remember { derivedStateOf { gridState.firstVisibleItemIndex >= 8 } }
    PullRefreshBox(refreshing, onPull, palette, Modifier.fillMaxSize()) {
    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(minSize = 160.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
    ) {
        if (header != null) item(key = "header", span = { GridItemSpan(maxLineSpan) }) { header() }
        items(groups, key = { it.first }) { (name, list) ->
            Card(
                onClick = { onOpen(name) },
                colors = CardDefaults.cardColors(containerColor = palette.surface),
                border = BorderStroke(1.dp, palette.alt),
                shape = RoundedCornerShape(18.dp),
            ) {
                CoverImage(
                    model = list.first().displayCoverUrl(),
                    title = name,
                    palette = palette,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().aspectRatio(638f / 1011f).background(palette.alt),
                )
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(name, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, maxLines = 1, overflow = scrollOverflow(), modifier = Modifier.scrollIfLong())
                    Text(if (list.size == 1) "1 card" else "${list.size} cards", color = palette.muted, fontSize = 12.sp)
                }
            }
        }
    }
    BackToTop(farDown, palette) { gridState.animateScrollToItem(0) }
    }
}

// Started and not finished: past the first half minute of track 1, or on a later track.
fun LanternCard.isInProgress(): Boolean {
    val p = progress ?: return false
    return !p.isFinished && (p.trackNum > 1 || p.positionSec >= 30)
}

/** Track index and position in ms to pick a book up from. */
fun LanternCard.resumePoint(): Pair<Int, Long> {
    val p = progress?.takeIf { isInProgress() } ?: return 0 to 0L
    val idx = tracks.indexOfFirst { it.num == p.trackNum }
    return if (idx < 0) 0 to 0L else idx to (p.positionSec * 1000).toLong()
}

@Composable
fun ListenProgressBar(card: LanternCard, palette: LanternPalette, fontSize: androidx.compose.ui.unit.TextUnit) {
    val (fraction, left) = card.listenProgress()
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(99.dp)).background(palette.alt)) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(99.dp)).background(palette.accent))
        }
        Text(formatLeft(left), color = palette.muted, fontSize = fontSize, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryCardTile(
    card: LanternCard,
    palette: LanternPalette,
    modifier: Modifier,
    onOpenCard: (LanternCard) -> Unit,
    showProgress: Boolean = false,
    onToggleUpNext: (LanternCard) -> Unit,
    onDetails: (LanternCard) -> Unit,
    /** Null for no shelf button. */
    shelfLabel: String?,
    onShelf: Boolean,
    /** Read only while the list of children is open. */
    shelfChildren: State<List<CuratedChild>>,
    onToggleShelf: (LanternCard, String) -> Unit,
    onLongPress: (LanternCard) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.alt),
        shape = RoundedCornerShape(18.dp),
        modifier = modifier.combinedClickable(
            onClickLabel = "Open ${card.title}",
            onClick = { onOpenCard(card) },
            onLongClickLabel = "More options",
            onLongClick = { onLongPress(card) },
        ),
    ) {
        Column {
            Box(modifier = Modifier.fillMaxWidth()) {
                CoverImage(
                    model = card.displayCoverUrl(),
                    title = card.title,
                    palette = palette,
                    contentDescription = card.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().aspectRatio(638f / 1011f).background(palette.alt),
                )
                if (card.inUpNext || card.progress?.isFinished == true) {
                    Row(
                        modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (card.inUpNext) {
                            Surface(
                                color = palette.accent,
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Bookmark,
                                    contentDescription = "Up Next",
                                    tint = Color.White,
                                    modifier = Modifier.padding(4.dp).size(14.dp),
                                )
                            }
                        }
                        if (card.progress?.isFinished == true) {
                            Surface(
                                color = Color(0xCC1E8E3E),
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = "Listened",
                                    tint = Color.White,
                                    modifier = Modifier.padding(4.dp).size(14.dp),
                                )
                            }
                        }
                    }
                }
                if (!showProgress && card.isInProgress()) {
                    Surface(
                        color = Color(0xCC151419),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                    ) {
                        Text(
                            "Resume",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                SavedCoverBadge(card.slug, Modifier.align(Alignment.BottomEnd).padding(8.dp))
                if (showProgress) {
                    ProgressRing(card, palette, Modifier.align(Alignment.TopEnd).padding(8.dp))
                }
            }
            Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val colors = palette.categoryColors(card.category)
                    Pill(
                        categoryLabel(card.category), colors.bg, colors.ink,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    card.languageCodes().filter { it == "en" || it == "es" }.sorted().forEach { code ->
                        Pill(languageLabel(code), palette.alt, palette.ink, border = palette.border)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = card.title,
                    color = palette.ink,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 15.sp,
                    lineHeight = 19.sp,
                    // Two lines so every tile is the same height; a third is cut off.
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = card.author,
                    color = palette.muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                // 3dp, so three 48dp buttons fit the narrowest tile (150dp, in the home rows).
                modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { onToggleUpNext(card) }) {
                    Icon(
                        imageVector = if (card.inUpNext) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                        contentDescription = upNextLabel(card),
                        tint = if (card.inUpNext) palette.accentInk else palette.muted,
                    )
                }
                if (shelfLabel != null) {
                    var picking by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = {
                            val only = shelfChildren.value.singleOrNull()
                            if (only != null) onToggleShelf(card, only.id) else picking = true
                        }) {
                            Icon(
                                imageVector = if (onShelf) Icons.Default.LibraryAddCheck else Icons.Default.LibraryAdd,
                                contentDescription = shelfLabel,
                                tint = if (onShelf) palette.accentInk else palette.muted,
                            )
                        }
                        if (picking) {
                            DropdownMenu(expanded = true, onDismissRequest = { picking = false }) {
                                CuratedChildItems(shelfChildren.value, card.slug) {
                                    picking = false
                                    onToggleShelf(card, it)
                                }
                            }
                        }
                    }
                }
                IconButton(onClick = { onDetails(card) }) {
                    Icon(Icons.Outlined.Info, contentDescription = "Details", tint = palette.muted)
                }
            }
        }
    }
}

/** A small rounded label: category and language on a tile. */
@Composable
internal fun Pill(text: String, bg: Color, ink: Color, modifier: Modifier = Modifier, border: Color? = null, fontSize: androidx.compose.ui.unit.TextUnit = 12.sp) {
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp),
        border = border?.let { BorderStroke(1.dp, it) },
        modifier = modifier,
    ) {
        Text(
            text,
            color = ink,
            fontSize = fontSize,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 1.dp),
        )
    }
}

/** Continue tiles: a ring on the cover shows how far through the card the listener is (web `ProgressRing`). */
@Composable
internal fun ProgressRing(card: LanternCard, palette: LanternPalette, modifier: Modifier = Modifier, ringSize: androidx.compose.ui.unit.Dp = 44.dp, fontSize: androidx.compose.ui.unit.TextUnit = 12.sp) {
    val (fraction, left) = card.listenProgress()
    val percent = ringPercent(fraction)
    Box(
        modifier = modifier
            .size(ringSize)
            .shadow(4.dp, CircleShape)
            .background(palette.surface, CircleShape)
            .semantics { contentDescription = "$percent% listened, ${formatLeft(left)}" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // The web ring is drawn in a 36 unit box: radius 15, stroke 4.
            val unit = size.minDimension / 36f
            val radius = 15f * unit
            val topLeft = androidx.compose.ui.geometry.Offset(size.width / 2 - radius, size.height / 2 - radius)
            val arc = androidx.compose.ui.geometry.Size(radius * 2, radius * 2)
            val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 4f * unit, cap = StrokeCap.Round)
            drawArc(palette.meterTrack, 0f, 360f, false, topLeft, arc, style = stroke)
            val dash = ringDash(fraction, 15.0)
            val sweep = (dash.filled / (dash.filled + dash.gap) * 360).toFloat()
            if (sweep > 0f) drawArc(palette.accentFill, -90f, sweep, false, topLeft, arc, style = stroke)
        }
        Text(
            "$percent%",
            color = palette.ink,
            fontSize = fontSize,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

/** Category chips, each in its category colour, plus the search button (web `Toolbar`). */
@Composable
fun LibraryToolbar(
    cards: List<LanternCard>,
    palette: LanternPalette,
    category: String,
    onCategory: (String) -> Unit,
    query: String,
    onQuery: (String) -> Unit,
    language: String,
    onLanguage: (String) -> Unit,
    age: String,
    onAge: (String) -> Unit,
    sort: String,
    onSort: (String) -> Unit,
    onClear: () -> Unit,
    /** Category chips to leave out (a child's "More books" has no Up Next or collections). */
    omit: Set<String> = emptySet(),
    horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp,
) {
    val cats = remember(cards, omit) {
        (listOf("all", "up_next") +
            (if (cards.any { it.collections.isNotEmpty() }) listOf("collections") else emptyList()) +
            cards.map { it.category.lowercase() }.filter { it.isNotBlank() }.distinct().sorted())
            .filter { it !in omit }
    }
    val languages = remember(cards) { cards.flatMap { it.languageCodes() }.distinct().sorted() }
    val ages = remember(cards) { availableAges(cards) }
    var searching by remember { mutableStateOf(false) }
    val trimmed = query.trim()
    val refined = language != "all" || age != "all" || sort != "title"

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = horizontalPadding, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        cats.forEach { cat ->
            val colors = palette.categoryColors(cat)
            val selected = category == cat
            FilterChip(
                selected = selected,
                onClick = { onCategory(cat) },
                label = {
                    Text(
                        when (cat) {
                            "all" -> "All"
                            "up_next" -> "Up Next"
                            else -> categoryLabel(cat)
                        },
                        fontFamily = HeadingFont,
                        fontWeight = FontWeight.Bold,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = colors.bg,
                    labelColor = colors.ink,
                    selectedContainerColor = colors.bg,
                    selectedLabelColor = colors.ink,
                    selectedLeadingIconColor = colors.ink,
                ),
                border = BorderStroke(if (selected) 2.dp else 0.dp, if (selected) colors.ink else Color.Transparent),
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(
            onClick = { searching = true },
            color = if (trimmed.isNotEmpty() || refined) palette.activeTrackBg else palette.surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, palette.border),
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                contentDescription = if (trimmed.isNotEmpty()) "Search: $trimmed" else "Search and filter"
            },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Default.Search, contentDescription = null, tint = palette.muted)
                Text(
                    trimmed.ifEmpty { "Search" },
                    color = if (trimmed.isEmpty()) palette.muted else palette.ink,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (refined) Box(Modifier.size(8.dp).clip(CircleShape).background(palette.accent))
            }
        }
        // While the sheet is open its own Clear is the only one.
        if ((trimmed.isNotEmpty() || refined) && !searching) {
            IconButton(onClick = onClear) {
                Icon(Icons.Default.Close, contentDescription = "Clear search and filters")
            }
        }
    }
    if (searching) {
        SearchSheet(
            palette = palette,
            query = query,
            onQuery = onQuery,
            language = language,
            languages = languages,
            onLanguage = onLanguage,
            age = age,
            ages = ages,
            onAge = onAge,
            sort = sort,
            onSort = onSort,
            onClear = onClear,
            onDismiss = { searching = false },
        )
    }
}

/** Search and filters in one sheet with a single Clear control (web `SearchModal`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchSheet(
    palette: LanternPalette,
    query: String,
    onQuery: (String) -> Unit,
    language: String,
    languages: List<String>,
    onLanguage: (String) -> Unit,
    age: String,
    ages: List<String>,
    onAge: (String) -> Unit,
    sort: String,
    onSort: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.surface,
        contentColor = palette.ink,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LanternField(
                    value = query,
                    onValueChange = onQuery,
                    placeholder = { Text("Search stories, authors, tracks...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onDismiss() }),
                    modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "Search library" },
                )
                // Disabled, not removed, when there is nothing to clear.
                IconButton(
                    onClick = onClear,
                    enabled = query.isNotEmpty() || language != "all" || age != "all" || sort != "title",
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Clear search and filters")
                }
            }
            // Three menus side by side are too narrow on a phone, so Sort moves down when Age is offered.
            val sortMenu: @Composable (Modifier) -> Unit = { modifier ->
                MenuField(
                    label = "Sort",
                    value = SORT_LABELS[sort] ?: SORT_LABELS.getValue("title"),
                    options = SORT_LABELS.keys.toList(),
                    optionLabel = { SORT_LABELS.getValue(it) },
                    onPick = onSort,
                    modifier = modifier,
                    palette = palette,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                MenuField(
                    label = "Language",
                    value = languageLabel(language),
                    options = listOf("all") + languages,
                    optionLabel = { languageLabel(it) },
                    onPick = onLanguage,
                    modifier = Modifier.weight(1f),
                    palette = palette,
                )
                if (ages.isEmpty()) sortMenu(Modifier.weight(1f))
                else MenuField(
                    label = "Age",
                    value = ageGroupLabel(age),
                    options = listOf("all") + ages,
                    optionLabel = { ageGroupLabel(it) },
                    onPick = onAge,
                    modifier = Modifier.weight(1f),
                    palette = palette,
                )
            }
            if (ages.isNotEmpty()) sortMenu(Modifier.fillMaxWidth())
            Button(onClick = onDismiss, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Done", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun MenuField(
    label: String,
    value: String,
    options: List<String>,
    optionLabel: (String) -> String,
    onPick: (String) -> Unit,
    palette: LanternPalette,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Column(modifier) {
        Text(label, color = palette.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Box {
            OutlinedButton(
                onClick = { open = true },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(value, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = palette.muted)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { opt ->
                    DropdownMenuItem(text = { Text(optionLabel(opt)) }, onClick = { open = false; onPick(opt) })
                }
            }
        }
    }
}

/** What the grid says when nothing matches, with Clear when a search or filter is the cause. */
@Composable
fun LibraryEmptyState(query: String, palette: LanternPalette, canClear: Boolean, onClear: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(emptyMessage(query), color = palette.ink, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        if (canClear) {
            OutlinedButton(onClick = onClear, shape = RoundedCornerShape(14.dp), modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Clear", fontWeight = FontWeight.Bold)
            }
        }
    }
}
