package app.lantern.player

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where the import is: the servers and book browser, or the import (review, then the running job). */
internal sealed class AbsImportStart {
    data class Review(val source: AbsSource, val items: List<AbsItem>) : AbsImportStart()
    data class Job(val id: String) : AbsImportStart()
}

private sealed class AbsDialog {
    data class Edit(val source: AbsSource?) : AbsDialog()
    data class Remove(val source: AbsSource) : AbsDialog()
}

/**
 * Import from Audiobookshelf on the Cards page (web `ImportView`): the servers to read from, and a browser for picking books
 * to make into cards. API keys are write-only: typed here, sent once, kept only in plain `remember` (never saved state) and never shown again.
 * A running import is picked up again on opening.
 */
@Composable
internal fun AbsImportPage(
    api: LanternApi,
    palette: LanternPalette,
    onOpenCard: suspend (String) -> String?,
    onLibraryChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var sources by remember { mutableStateOf<List<AbsSource>?>(null) }
    var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf("") }
    var dialog by remember { mutableStateOf<AbsDialog?>(null) }
    var importStart by remember { mutableStateOf<AbsImportStart?>(null) }
    // A new browser (and so a fresh book list) after cards were made.
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    suspend fun load() {
        api.fetchAbsSources().fold(
            onSuccess = { sources = it; error = "" },
            onFailure = { error = failText(it, "Couldn't load the servers", onSessionExpired) },
        )
    }
    LaunchedEffect(Unit) {
        load()
        // An import left running comes back on screen.
        api.fetchAbsJobs().onSuccess { jobs -> runningJobId(jobs)?.let { if (importStart == null) importStart = AbsImportStart.Job(it) } }
    }

    fun test(source: AbsSource) {
        scope.launch {
            testing = source.id
            notice = ""
            api.testAbsSource(source.id).fold(
                onSuccess = { notice = testNotice(source.name, it) },
                onFailure = { error = failText(it, "Couldn't test the server", onSessionExpired) },
            )
            testing = ""
            load()
        }
    }

    val start = importStart
    if (start != null) {
        AbsImportScreen(
            api, palette, start,
            onClose = { importStart = null; revision++; onLibraryChanged() },
            onSessionExpired = onSessionExpired,
        )
        return
    }

    val list = sources
    val servers: LazyListScope.() -> Unit = {
        serverItems(palette, list, error, notice, testing, onAdd = { dialog = AbsDialog.Edit(null) }, onTest = { test(it) }, onEdit = { dialog = AbsDialog.Edit(it) }, onRemove = { dialog = AbsDialog.Remove(it) })
    }
    if (list.isNullOrEmpty()) {
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "abs-title") { SectionTitle("Import from Audiobookshelf", palette) }
            servers()
        }
    } else {
        key(revision) {
            AbsBrowser(
                api, palette, list, header = servers,
                onMakeCards = { source, picked -> importStart = AbsImportStart.Review(source, picked) },
                onOpenCard = onOpenCard, onSessionExpired = onSessionExpired,
            )
        }
    }

    when (val d = dialog) {
        is AbsDialog.Edit -> SourceDialog(
            api, palette, d.source, onSessionExpired,
            onClose = { dialog = null },
            onSaved = { id, isNew ->
                dialog = null
                scope.launch {
                    load()
                    // A new server is tried straight away, so the status line says whether it worked.
                    if (isNew) {
                        api.testAbsSource(id).onSuccess { notice = if (it.ok) "Connected." else it.error }
                        load()
                    }
                }
            },
        )
        is AbsDialog.Remove -> RemoveDialog(api, palette, d.source, onSessionExpired, onClose = { dialog = null }, onDone = { dialog = null; scope.launch { load() } })
        null -> Unit
    }
}

/** The servers block at the top of the page: one box per server with Test, Edit and Remove. */
private fun LazyListScope.serverItems(
    palette: LanternPalette,
    list: List<AbsSource>?,
    error: String,
    notice: String,
    testing: String,
    onAdd: () -> Unit,
    onTest: (AbsSource) -> Unit,
    onEdit: (AbsSource) -> Unit,
    onRemove: (AbsSource) -> Unit,
) {
    item(key = "abs-head") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            SectionTitle("Audiobookshelf servers", palette)
            AbsButton("Add a server", palette, onClick = onAdd)
        }
    }
    if (error.isNotEmpty()) item(key = "abs-error") { ErrorText(error, palette) }
    if (list == null) {
        if (error.isEmpty()) item(key = "abs-loading") { EmptyNote("Loading…", palette) }
        return
    }
    if (list.isEmpty()) item(key = "abs-none") { EmptyNote("No servers yet. Add one with its address and an API key.", palette) }
    items(list.size, key = { "abs-source-${list[it].id}" }) { i ->
        val s = list[i]
        Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(s.name, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, fontFamily = HeadingFont)
                Text(s.baseUrl, color = palette.muted, fontSize = 13.sp, maxLines = 1)
                Text(sourceStatus(s), color = if (s.lastError.isNullOrBlank()) palette.muted else palette.dangerInk, fontSize = 13.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AbsTonalButton(if (testing == s.id) "Testing…" else "Test", palette, enabled = testing != s.id) { onTest(s) }
                AbsTonalButton("Edit", palette) { onEdit(s) }
                AbsTonalButton("Remove", palette, danger = true) { onRemove(s) }
            }
        }
    }
    if (notice.isNotEmpty()) item(key = "abs-notice") { Text(notice, color = palette.ink, fontSize = 13.sp) }
    item(key = "abs-note") {
        EmptyNote("API keys are kept on this server and never shown again. Audio and covers come through Lantern, so Audiobookshelf can stay private.", palette)
    }
}

@Composable
private fun SourceDialog(
    api: LanternApi,
    palette: LanternPalette,
    source: AbsSource?,
    onSessionExpired: () -> Unit,
    onClose: () -> Unit,
    onSaved: (id: String, isNew: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf(source?.name.orEmpty()) }
    var address by remember { mutableStateOf(source?.baseUrl.orEmpty()) }
    // Plain remember: the typed key never reaches saved state.
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun submit() {
        val bad = sourceFieldsValid(name, address, key, isNew = source == null)
        if (bad.isNotEmpty()) { error = bad; return }
        busy = true
        error = ""
        scope.launch {
            val r = if (source == null) api.addAbsSource(name, address, key) else api.editAbsSource(source.id, name, address, key)
            r.fold(
                onSuccess = { onSaved(it.id, source == null) },
                onFailure = { error = failText(it, "Couldn't save the server", onSessionExpired); busy = false },
            )
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(if (source != null) "Edit ${source.name}" else "Add an Audiobookshelf server") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                EditField(name, { name = it.take(60) }, "Name", palette)
                LanternField(
                    value = address, onValueChange = { address = it.take(300) }, singleLine = true, label = { Text("Address") },
                    placeholder = { Text("https://audiobooks.example.com") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
                )
                LanternField(
                    value = key, onValueChange = { key = it }, singleLine = true, label = { Text("API key") },
                    // The stored key belongs to the address it was given for, so a new address needs it again.
                    placeholder = {
                        Text(
                            when {
                                source == null -> ""
                                address.trim().trimEnd('/') != source.baseUrl -> "Enter the key again for the new address"
                                else -> "Leave blank to keep the current key"
                            },
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
                )
                EmptyNote("Create the key in Audiobookshelf under Settings, then API Keys. Lantern only reads.", palette)
                ErrorText(error, palette)
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { submit() }) { Text(if (source != null) "Save" else "Add server") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Cancel") } },
    )
}

@Composable
private fun RemoveDialog(api: LanternApi, palette: LanternPalette, source: AbsSource, onSessionExpired: () -> Unit, onClose: () -> Unit, onDone: () -> Unit) {
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Remove ${source.name}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Lantern forgets this server and its key. Audiobookshelf itself is not touched.")
                ErrorText(error, palette)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    api.deleteAbsSource(source.id).fold(
                        onSuccess = { onDone() },
                        onFailure = { error = failText(it, "Couldn't remove the server", onSessionExpired); busy = false },
                    )
                }
            }) { Text("Remove server", color = palette.dangerInk) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Cancel") } },
    )
}

@Composable
internal fun absCheckColors(palette: LanternPalette) =
    CheckboxDefaults.colors(checkedColor = palette.accentFill, checkmarkColor = palette.onAccent, uncheckedColor = palette.muted)

/** The card for a group of controls: warm border, rounded, same as the card editor's groups. */
internal fun Modifier.absBox(palette: LanternPalette, radius: Int = 16): Modifier {
    val shape = RoundedCornerShape(radius.dp)
    return fillMaxWidth().clip(shape).background(palette.surface).border(1.dp, palette.border, shape).padding(14.dp)
}

/** The main button: accent fill, like Save in the card editor. */
@Composable
internal fun AbsButton(text: String, palette: LanternPalette, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    LanternButton(enabled = enabled, onClick = onClick, modifier = modifier) { Text(text, fontWeight = FontWeight.Bold) }
}

/** A secondary action: soft fill with accent text, or red text for something that removes. */
@Composable
internal fun AbsTonalButton(text: String, palette: LanternPalette, modifier: Modifier = Modifier, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    LanternTonalButton(enabled = enabled, danger = danger, onClick = onClick, modifier = modifier) { Text(text, fontWeight = FontWeight.Bold) }
}

/** A drop-down for a list of value and label pairs, drawn like a text field: small label above the chosen value. */
@Composable
internal fun AbsPicker(label: String, options: List<Pair<String, String>>, value: String, palette: LanternPalette, modifier: Modifier = Modifier, enabled: Boolean = true, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    Box(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(shape).background(palette.bg).border(1.dp, palette.border, shape)
                .clickable(enabled = enabled) { open = true }.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = palette.muted, fontSize = 12.sp, maxLines = 1)
                Text(options.firstOrNull { it.first == value }?.second ?: value, color = if (enabled) palette.ink else palette.muted, fontSize = 15.sp, maxLines = 1)
            }
            Text("▾", color = palette.accentInk, fontSize = 16.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (v, l) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; onPick(v) }) }
        }
    }
}

/**
 * The book browser (web `AbsBrowser`): server and library, one search box, sort, "All / Not yet added", equal-height tiles,
 * 24 to a page, and a bar that stays at the bottom with the count, Select all on this page and Review and import.
 * [header] adds the servers block at the top of the scrolling list.
 */
@Composable
private fun AbsBrowser(
    api: LanternApi,
    palette: LanternPalette,
    sources: List<AbsSource>,
    header: LazyListScope.() -> Unit,
    onMakeCards: (AbsSource, List<AbsItem>) -> Unit,
    onOpenCard: suspend (String) -> String?,
    onSessionExpired: () -> Unit,
) {
    var chosenSource by remember { mutableStateOf(sources[0].id) }
    val source = sources.firstOrNull { it.id == chosenSource } ?: sources[0]
    val sourceId = source.id
    var libraries by remember { mutableStateOf<List<AbsLibrary>>(emptyList()) }
    // The library is remembered with its server, so a stale one is never asked of a different server.
    var chosenLibrary by remember { mutableStateOf("" to "") }
    val libraryId = if (chosenLibrary.first == sourceId) chosenLibrary.second else ""
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var added by remember { mutableStateOf(ABS_SHOW_ALL) }
    var sort by remember { mutableStateOf("title") }
    var page by remember { mutableIntStateOf(1) }
    var data by remember { mutableStateOf<AbsItemPage?>(null) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var openProblem by remember { mutableStateOf("") }
    var selection by remember { mutableStateOf<AbsSelection>(emptyMap()) }
    var detail by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // A new server means a new library list, and nothing picked on the old one carries over.
    LaunchedEffect(sourceId) {
        libraries = emptyList(); data = null; problem = ""; selection = emptyMap(); detail = null
        api.fetchAbsLibraries(sourceId).fold(
            onSuccess = {
                libraries = it
                chosenLibrary = sourceId to (it.firstOrNull()?.id ?: "")
                if (it.isEmpty()) problem = "This server has no audiobook libraries."
            },
            onFailure = { problem = failText(it, "Couldn't read the libraries", onSessionExpired) },
        )
    }
    // A new library: a fresh start.
    LaunchedEffect(sourceId, libraryId) {
        query = ""; search = ""; added = ABS_SHOW_ALL; sort = "title"; page = 1
        selection = emptyMap(); detail = null; data = null
    }
    // Typing waits a moment before searching.
    LaunchedEffect(query) {
        delay(350)
        if (query.trim() != search) { search = query.trim(); page = 1 }
    }
    LaunchedEffect(sourceId, libraryId, page, search, added, sort) {
        if (libraryId.isEmpty()) return@LaunchedEffect
        loading = true
        api.fetchAbsItems(sourceId, libraryId, absItemsQuery(page, search, AbsFilterKind.NONE, "", added, sort)).fold(
            onSuccess = { data = it; problem = "" },
            onFailure = { problem = failText(it, "Couldn't read the books", onSessionExpired) },
        )
        loading = false
    }

    val items = data?.items.orEmpty()
    val pages = data?.let { pageCount(it.total, it.limit) } ?: 1
    val picked = selection.values.toList()

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            header()
            item(key = "abs-pick-title") { SectionTitle("Pick books", palette) }
            item(key = "abs-toolbar") {
                Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AbsPicker("Server", sources.map { it.id to it.name }, sourceId, palette) { chosenSource = it }
                    AbsPicker("Library", libraries.map { it.id to it.name }, libraryId, palette, enabled = libraries.isNotEmpty()) { chosenLibrary = sourceId to it }
                    EditField(query, { query = it.take(200) }, "Search", palette, placeholder = "Title, author or series")
                    AbsPicker(if (search.isNotEmpty()) "Sort (best match first)" else "Sort", ABS_SORT_OPTIONS, sort, palette, enabled = search.isEmpty()) { sort = it; page = 1 }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Cards", color = palette.muted, fontSize = 13.sp, modifier = Modifier.padding(end = 4.dp))
                        LanternChip("All", added == ABS_SHOW_ALL) { added = ABS_SHOW_ALL; page = 1 }
                        LanternChip("Not yet added", added == ABS_SHOW_NEW) { added = ABS_SHOW_NEW; page = 1 }
                    }
                }
            }
            if (problem.isNotEmpty()) item(key = "abs-problem") { ErrorText(problem, palette) }
            if (openProblem.isNotEmpty()) item(key = "abs-open-problem") { ErrorText(openProblem, palette) }
            if (data?.truncated == true) item(key = "abs-truncated") { EmptyNote("Showing the first 100 matches. Refine your search to narrow it down.", palette) }
            if (problem.isEmpty() && data != null && items.isEmpty() && !loading) item(key = "abs-none") { EmptyNote(booksEmptyMessage(search, added), palette) }
            if (loading && data == null && problem.isEmpty()) item(key = "abs-loading") { EmptyNote("Loading…", palette) }

            val rows = items.chunked(2)
            items(rows.size, key = { "abs-row-${rows[it].first().id}" }) { r ->
                Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    rows[r].forEach { item ->
                        BookTile(
                            item, selection.containsKey(item.id), palette, modifier = Modifier.weight(1f).fillMaxHeight(),
                            onToggle = { selection = toggleItem(selection, item, it) },
                            onDetail = { detail = item.id },
                            onOpen = item.cardSlug?.let { slug -> { openProblem = ""; scope.launch { onOpenCard(slug)?.let { openProblem = it } } } },
                        )
                    }
                    if (rows[r].size == 1) Spacer(Modifier.weight(1f))
                }
            }
            if (data != null && pages > 1) item(key = "abs-pager") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    AbsTonalButton("Previous", palette, enabled = page > 1) { page -= 1; scope.launch { listState.animateScrollToItem(0) } }
                    Text("Page $page of $pages · ${countText(data?.total ?: 0, "book")}", color = palette.muted, fontSize = 12.sp)
                    AbsTonalButton("Next", palette, enabled = page < pages) { page += 1; scope.launch { listState.animateScrollToItem(0) } }
                }
            }
        }

        Surface(color = palette.surface, shadowElevation = 6.dp, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        selectedText(picked.size), fontSize = 14.sp, modifier = Modifier.weight(1f),
                        color = if (picked.isEmpty()) palette.muted else palette.accentInk, fontWeight = if (picked.isEmpty()) FontWeight.Normal else FontWeight.Bold,
                    )
                    if (picked.isNotEmpty()) TextButton(onClick = { selection = emptyMap() }) { Text("Clear", color = palette.accentInk) }
                }
                LanternCheckRow(
                    allPicked(selection, items), { selection = togglePage(selection, items) },
                    Modifier.fillMaxWidth(), enabled = items.any { !it.added }, colors = absCheckColors(palette),
                ) {
                    Text("Select all on this page", color = palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                }
                AbsButton(reviewButtonText(picked.size), palette, modifier = Modifier.fillMaxWidth(), enabled = picked.isNotEmpty()) { onMakeCards(source, picked) }
                if (picked.isEmpty()) Text("Tick the books to turn into cards.", color = palette.muted, fontSize = 12.sp)
            }
        }
    }

    detail?.let { id -> AbsDetailDialog(api, palette, sourceId, id, onSessionExpired, onClose = { detail = null }) }
}

/** One book as a tile: cover with a tick box, title, author and length. Tiles in a row are the same height. */
@Composable
private fun BookTile(
    item: AbsItem,
    on: Boolean,
    palette: LanternPalette,
    modifier: Modifier,
    onToggle: (Boolean) -> Unit,
    onDetail: () -> Unit,
    onOpen: (() -> Unit)?,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier.clip(shape).background(if (on) palette.alt else palette.surface)
            .border(if (on) 2.dp else 1.dp, if (on) palette.accentFill else palette.border, shape)
            .clickable(onClickLabel = "Details for ${item.title}") { onDetail() }.padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(palette.alt)) {
            AsyncImage(model = item.coverUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            if (!item.added) Checkbox(
                checked = on, colors = absCheckColors(palette), onCheckedChange = onToggle,
                modifier = Modifier.align(Alignment.TopStart).padding(2.dp).clip(RoundedCornerShape(50)).background(palette.surface.copy(alpha = 0.85f))
                    .semantics { contentDescription = "Select ${item.title}" },
            )
        }
        Text(item.title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
        Text(itemSubtitle(item).ifEmpty { " " }, color = palette.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (item.duration > 0) durationText(item.duration) else " ", color = palette.muted, fontSize = 12.sp)
        if (item.added) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Already added", color = palette.muted, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).background(palette.alt).padding(horizontal = 8.dp, vertical = 2.dp))
                if (onOpen != null) Text("Open", color = palette.accentInk, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.clickable(onClickLabel = "Open the card for ${item.title}") { onOpen() }.padding(vertical = 4.dp))
            }
        }
    }
}

/** One book's details from Audiobookshelf, read only. */
@Composable
private fun AbsDetailDialog(api: LanternApi, palette: LanternPalette, sourceId: String, itemId: String, onSessionExpired: () -> Unit, onClose: () -> Unit) {
    var detail by remember(itemId) { mutableStateOf<AbsDetail?>(null) }
    var error by remember(itemId) { mutableStateOf("") }
    LaunchedEffect(sourceId, itemId) {
        api.fetchAbsDetail(sourceId, itemId).fold(
            onSuccess = { detail = it },
            onFailure = { error = failText(it, "Couldn't read the book", onSessionExpired) },
        )
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(detail?.title ?: "Book details") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                ErrorText(error, palette)
                val d = detail
                if (d == null) {
                    if (error.isEmpty()) EmptyNote("Loading…", palette)
                } else {
                    AsyncImage(
                        model = d.coverUrl, contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.size(120.dp).clip(RoundedCornerShape(8.dp)).background(palette.alt),
                    )
                    if (d.subtitle.isNotBlank()) Text(d.subtitle, fontSize = 13.sp)
                    val sum = detailSummary(d)
                    if (sum.isNotEmpty()) Text(sum, color = palette.muted, fontSize = 13.sp)
                    val parts = if (d.chapters.isNotEmpty()) countText(d.chapters.size, "chapter") else countText(d.tracks.size, "part")
                    Text("${durationText(d.duration)} · $parts${if (d.added) " · Already added" else ""}", color = palette.muted, fontSize = 13.sp)
                    if (d.genres.isNotEmpty()) Text(d.genres.joinToString(", "), color = palette.muted, fontSize = 13.sp)
                    if (d.description.isNotBlank()) Text(d.description, fontSize = 13.sp)
                    if (d.chapters.isNotEmpty()) d.chapters.forEach { c ->
                        Row { Text(c.title, fontSize = 13.sp, modifier = Modifier.weight(1f)); Text(durationText(c.end - c.start), color = palette.muted, fontSize = 12.sp) }
                    } else d.tracks.forEach { t ->
                        Row { Text(t.title, fontSize = 13.sp, modifier = Modifier.weight(1f)); Text(durationText(t.duration), color = palette.muted, fontSize = 12.sp) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}
