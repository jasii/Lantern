package app.lantern.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A short message for the child (a refused book), with a way to dismiss it. */
@Composable
fun ChildNotice(text: String, palette: LanternPalette, tv: Boolean, modifier: Modifier = Modifier, onDismiss: () -> Unit) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.alt)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { contentDescription = text },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = palette.ink, fontSize = if (tv) 20.sp else 15.sp, modifier = Modifier.weight(1f))
        if (tv) TvActionChip("OK", palette, onClick = onDismiss)
        else TextButton(onClick = onDismiss) { Text("OK") }
    }
}

/**
 * Story lock (web `StoryView`): one big cover and one play/pause button. Nothing else to browse.
 * [here] means the player holds this book; [progress] is 0..1 of the current track.
 */
@Composable
fun StoryLockScreen(
    card: LanternCard?,
    loaded: Boolean,
    palette: LanternPalette,
    tv: Boolean,
    here: Boolean,
    playing: Boolean,
    loading: Boolean,
    trackIdx: Int,
    progress: Float,
    modifier: Modifier = Modifier,
    onTap: (LanternCard) -> Unit,
) {
    if (card == null) {
        if (!loaded) return
        Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text("Ask a grown-up to pick a story.", color = palette.muted, fontSize = if (tv) 26.sp else 18.sp, textAlign = TextAlign.Center)
        }
        return
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(card.slug) { if (tv) runCatching { focus.requestFocus() } }
    val label = if (playing) "Pause" else if (here) "Resume" else "Play"
    val track = card.tracks.getOrNull(if (here) trackIdx else 0)
    val cover: @Composable (Modifier) -> Unit = { m ->
        CoverImage(
            model = card.coverUrl,
            title = card.title,
            palette = palette,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = m.aspectRatio(638f / 1011f).clip(RoundedCornerShape(20.dp)).background(palette.alt),
        )
    }
    val controls: @Composable (Modifier) -> Unit = { m ->
        Column(m, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                card.title,
                color = palette.ink,
                fontFamily = HeadingFont,
                fontWeight = FontWeight.ExtraBold,
                fontSize = if (tv) 34.sp else 26.sp,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (track != null) Text("Track ${track.num} of ${card.tracks.size}", color = palette.muted, fontSize = if (tv) 20.sp else 15.sp)
            if (here) LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = palette.accent,
                trackColor = palette.alt,
            )
            Spacer(Modifier.height(6.dp))
            val text = if (loading && here && !playing) "Loading…" else label
            if (tv) TvActionChip(text, palette, highlighted = true, modifier = Modifier.focusRequester(focus)) { onTap(card) }
            else Button(
                onClick = { onTap(card) },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accentFill, contentColor = palette.onAccent),
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { contentDescription = label },
            ) { Text(text, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold) }
        }
    }
    if (tv) {
        Row(modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(40.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
            cover(Modifier.fillMaxHeight(0.9f))
            controls(Modifier.widthIn(max = 460.dp))
        }
    } else {
        Column(modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
            cover(Modifier.weight(1f, fill = false).fillMaxWidth(0.7f))
            controls(Modifier.fillMaxWidth())
        }
    }
}

/**
 * "More books" for a curated child (web `MoreBooks`): a parent's PIN first, then every book with
 * "Add to shelf". Closes on Done, Back or [MORE_BOOKS_IDLE_MS] without a touch or key press; the caller
 * ends the unlock on the server and reloads the library in [onClose].
 */
@Composable
fun MoreBooksFlow(
    api: LanternApi,
    palette: LanternPalette,
    tv: Boolean,
    onClose: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var unlocked by remember { mutableStateOf(false) }
    // Back always runs the close path (end-unlock, reload), also from the PIN pad.
    BackHandler(onBack = onClose)
    var touched by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // The five minutes run from the last touch or key press anywhere in this view.
    LaunchedEffect(touched) {
        delay(idleLeftMs(touched, System.currentTimeMillis()).coerceAtLeast(1L))
        onClose()
    }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        touched = System.currentTimeMillis()
                    }
                }
            }
            .onPreviewKeyEvent { touched = System.currentTimeMillis(); false },
    ) {
        if (!unlocked) {
            PinPad(
                profile = Profile(id = "", username = "Parent", role = "parent"),
                palette = palette,
                tv = tv,
                autoChecked = false,
                onAutoChange = {},
                title = "Parent PIN",
                showAuto = false,
                onSubmit = { pin ->
                    var message: String? = null
                    api.parentUnlock(pin)
                        .onSuccess { unlocked = true }
                        .onFailure {
                            if (it is SessionExpired) onSessionExpired()
                            message = friendlyError(it, "Couldn't do that. Try again.")
                        }
                    message
                },
                onBack = onClose,
            )
        } else {
            MoreBooksList(api, palette, tv, onClose, onSessionExpired, onActivity = { touched = System.currentTimeMillis() })
        }
    }
}

@Composable
private fun MoreBooksList(
    api: LanternApi,
    palette: LanternPalette,
    tv: Boolean,
    onClose: () -> Unit,
    onSessionExpired: () -> Unit,
    /** Search, filters and the details sheet sit in their own windows: they report touches here so the idle timer restarts. */
    onActivity: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var category by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var language by remember { mutableStateOf("all") }
    var selectedAge by remember { mutableStateOf("all") }
    var sort by remember { mutableStateOf("title") }
    var page by remember { mutableStateOf(1) }
    var detailsCard by remember { mutableStateOf<LanternCard?>(null) }
    var books by remember { mutableStateOf<List<LanternCard>?>(null) }
    var error by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf<String?>(null) }
    val done = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        api.fetchLibrary(all = true)
            .onSuccess { books = moreBooksList(it) }
            .onFailure {
                if (it is SessionExpired) onSessionExpired()
                error = "Couldn't load more books. Try again."
            }
    }
    LaunchedEffect(books) { if (tv) runCatching { done.requestFocus() } }

    fun add(card: LanternCard) {
        adding = card.slug
        error = ""
        scope.launch {
            api.addToShelf(card.slug)
                .onSuccess { books = books?.let { markOnShelf(it, card.slug) } }
                .onFailure {
                    if (it is SessionExpired) onSessionExpired()
                    error = friendlyError(it, "That didn't work. Ask a grown-up to enter their PIN again.")
                    // The rules may have changed: show the list as the server sees it now.
                    api.fetchLibrary(all = true).onSuccess { fresh -> books = moreBooksList(fresh) }
                }
            adding = null
        }
    }

    Column(Modifier.fillMaxSize().background(palette.bg).systemBarsPadding().padding(horizontal = if (tv) 48.dp else 16.dp, vertical = if (tv) 27.dp else 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "More books",
                color = palette.ink,
                fontFamily = HeadingFont,
                fontWeight = FontWeight.ExtraBold,
                fontSize = if (tv) 34.sp else 26.sp,
                modifier = Modifier.weight(1f),
            )
            if (tv) TvActionChip("Done", palette, highlighted = true, modifier = Modifier.focusRequester(done), onClick = onClose)
            else Button(
                onClick = onClose,
                colors = ButtonDefaults.buttonColors(containerColor = palette.accentFill, contentColor = palette.onAccent),
            ) { Text("Done", fontWeight = FontWeight.ExtraBold) }
        }
        if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = if (tv) 18.sp else 14.sp, modifier = Modifier.padding(bottom = 8.dp))
        val list = books
        when {
            list == null -> if (error.isEmpty()) Text("Loading…", color = palette.muted)
            list.isEmpty() -> Text("There are no other books yet.", color = palette.muted, fontSize = if (tv) 20.sp else 16.sp)
            else -> {
                val age = remember(list, selectedAge) { activeAge(list, selectedAge) }
                LibraryToolbar(
                    cards = list,
                    palette = palette,
                    category = category,
                    onCategory = { onActivity(); category = it; page = 1 },
                    query = query,
                    onQuery = { onActivity(); query = it; page = 1 },
                    language = language,
                    onLanguage = { onActivity(); language = it; page = 1 },
                    age = age,
                    onAge = { onActivity(); selectedAge = it; page = 1 },
                    sort = sort,
                    onSort = { onActivity(); sort = it; page = 1 },
                    onClear = { onActivity(); query = ""; language = "all"; selectedAge = "all"; sort = "title"; page = 1 },
                    omit = MORE_BOOKS_OMIT_CATEGORIES,
                    horizontalPadding = 0.dp,
                )
                val filtered = remember(list, category, language, age, query, sort) {
                    filterLibraryCards(list, category, null, language, query, sort, age)
                }
                val slice = pageOf(filtered, page)
                val gridState = rememberLazyGridState()
                LaunchedEffect(slice.page) { gridState.scrollToItem(0) }
                if (filtered.isEmpty()) {
                    LibraryEmptyState(
                        query = query,
                        palette = palette,
                        canClear = query.isNotBlank() || language != "all" || age != "all" || category != "all",
                        onClear = { onActivity(); query = ""; language = "all"; selectedAge = "all"; sort = "title"; category = "all"; page = 1 },
                    )
                } else LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(minSize = if (tv) 190.dp else 170.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(slice.items, key = { it.slug }) { card ->
                        MoreBooksTile(
                            card = card,
                            palette = palette,
                            tv = tv,
                            busy = adding == card.slug,
                            onInfo = { onActivity(); detailsCard = card },
                            onAdd = { onActivity(); add(card) },
                        )
                    }
                    if (slice.pages > 1) {
                        item(key = "pager", span = { GridItemSpan(maxLineSpan) }) {
                            MoreBooksPager(slice, filtered.size, palette) { onActivity(); page = it }
                        }
                    }
                }
            }
        }
    }

    detailsCard?.let { target ->
        CardDetailsSheet(
            listed = books?.firstOrNull { it.slug == target.slug } ?: target,
            palette = palette,
            parent = false,
            onPlay = {},
            onToggleUpNext = {},
            onDismiss = { onActivity(); detailsCard = null },
            canPlay = false,
        )
    }
}

/** Categories that mean nothing to a child's "More books": there is no Up Next, and collection tiles are not shown. */
private val MORE_BOOKS_OMIT_CATEGORIES = setOf("up_next", "collections")

/**
 * One book. Cover ratio is fixed and the title always takes two lines, so every tile is the same height;
 * Info opens the details (nothing to play) and Add to shelf puts the book on the shelf.
 */
@Composable
private fun MoreBooksTile(
    card: LanternCard,
    palette: LanternPalette,
    tv: Boolean,
    busy: Boolean,
    onInfo: () -> Unit,
    onAdd: () -> Unit,
) {
    Column(
        Modifier.clip(RoundedCornerShape(18.dp)).background(palette.surface).padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CoverImage(
            model = card.coverUrl,
            title = card.title,
            palette = palette,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxWidth().aspectRatio(638f / 1011f).clip(RoundedCornerShape(12.dp)).background(palette.alt),
        )
        Text(
            card.title,
            color = palette.ink,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = if (tv) 17.sp else 16.sp,
            textAlign = TextAlign.Center,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onInfo, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Info, contentDescription = "Details for ${card.title}", tint = palette.ink)
            }
            if (canAddToShelf(card)) {
                if (tv) TvActionChip(if (busy) "Adding…" else "Add to shelf", palette, modifier = Modifier.weight(1f)) { if (!busy) onAdd() }
                else Button(
                    onClick = onAdd,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = "Add ${card.title} to the shelf" },
                ) { Text("Add to shelf", maxLines = 1, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
            } else {
                Text(
                    "On the shelf",
                    color = palette.muted,
                    fontWeight = FontWeight.Bold,
                    fontSize = if (tv) 16.sp else 14.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** Previous, "Page 2 of 5" and Next under the grid (web `Pager`). */
@Composable
private fun MoreBooksPager(slice: PageSlice<LanternCard>, total: Int, palette: LanternPalette, onPage: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(onClick = { onPage(slice.page - 1) }, enabled = slice.page > 1, modifier = Modifier.heightIn(min = 48.dp)) { Text("‹ Prev") }
        Text("Page ${slice.page} of ${slice.pages} · $total cards", color = palette.muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.weight(1f, fill = false))
        OutlinedButton(onClick = { onPage(slice.page + 1) }, enabled = slice.page < slice.pages, modifier = Modifier.heightIn(min = 48.dp)) { Text("Next ›") }
    }
}
