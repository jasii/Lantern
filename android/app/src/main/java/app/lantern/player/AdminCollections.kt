package app.lantern.player

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

/**
 * The server admin's Collections tab (web `CollectionsTab`): AI suggestions, the list with create and restore,
 * and one collection's page (rename, art, sharing, cards). [onPending] reports how many suggestions wait, for the tab's badge.
 */
@Composable
internal fun AdminCollectionsSection(api: LanternApi, palette: LanternPalette, onPending: (Int) -> Unit, onSessionExpired: () -> Unit) {
    val collections = rememberAdminLoad(Unit, "Couldn't load the collections", onSessionExpired) { api.fetchCollections() }
    val suggestions = rememberAdminLoad(Unit, "Couldn't load the suggestions", onSessionExpired) { api.fetchSuggestions() }
    var openKey by rememberSaveable { mutableStateOf<String?>(null) }
    // An edit can change the key before the reload has it; keep showing the old collection until then.
    var last by remember { mutableStateOf<AdminCollection?>(null) }
    // Shown on a collection that was just created when sharing it failed.
    var notice by remember { mutableStateOf("") }
    val data = collections.data
    val found = data?.collections?.firstOrNull { it.key == openKey }
    if (found != null) last = found
    val open = if (openKey == null) null else found ?: last
    // Kept here so coming back from a collection lands at the same place in the list.
    val listState = rememberLazyListState()

    LaunchedEffect(suggestions.data) { suggestions.data?.let { onPending(it.size) } }
    val reload = { collections.reload(); suggestions.reload() }

    if (open != null && data != null) {
        BackHandler { openKey = null }
        CollectionDetail(
            key = open.key, collection = open, library = data.library, api = api, palette = palette, notice = notice,
            onKeyChange = { openKey = it }, reload = reload, onSessionExpired = onSessionExpired,
        )
    } else {
        CollectionList(
            api = api, palette = palette, collections = data?.collections, loadError = collections.error,
            suggestions = suggestions.data, suggestionError = suggestions.error,
            onOpen = { notice = ""; openKey = it },
            onShareFailed = { key, message -> notice = message; openKey = key },
            reload = reload, onSessionExpired = onSessionExpired, listState = listState,
        )
    }
}

@Composable
private fun SourcePill(source: String, palette: LanternPalette) {
    Text(
        collectionSourceLabel(source), color = palette.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(palette.alt).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** A small cover with a name and a line below it, for a card or a collection. */
@Composable
private fun CoverRow(cover: String?, title: String, detail: String, palette: LanternPalette, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AsyncImage(
            model = cover, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.size(width = 34.dp, height = 54.dp).clip(RoundedCornerShape(6.dp)).background(palette.alt),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, color = palette.muted, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable
internal fun BookRow(book: CollectionBook, palette: LanternPalette, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) =
    CoverRow(book.cover, book.title, book.author, palette, modifier, trailing)

@Composable
private fun CollectionList(
    api: LanternApi,
    palette: LanternPalette,
    collections: List<AdminCollection>?,
    loadError: String,
    suggestions: List<CollectionSuggestion>?,
    suggestionError: String,
    onOpen: (String) -> Unit,
    onShareFailed: (String, String) -> Unit,
    reload: () -> Unit,
    onSessionExpired: () -> Unit,
    listState: LazyListState,
) {
    var making by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    // New collections go to every household unless this is unticked.
    var shareAll by rememberSaveable { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clean = cleanCollectionName(name)

    fun create() {
        val wanted = clean ?: return
        scope.launch {
            busy = true; error = ""
            api.createCollection(wanted).fold(
                onSuccess = { key ->
                    name = ""; making = false
                    if (shareAll) api.shareCollectionWithAll(key).onFailure {
                        // The collection exists; open it so "Share with" can be tried again.
                        onShareFailed(key, "The collection was created but not shared: ${failText(it, "Couldn't share it.", onSessionExpired)} Use \"Share with\" below to try again.")
                    }
                    reload()
                },
                onFailure = { error = failText(it, "Couldn't create the collection", onSessionExpired) },
            )
            busy = false
        }
    }

    fun restore(c: AdminCollection) {
        scope.launch {
            error = ""
            api.restoreCollection(c.key).fold(onSuccess = { reload() }, onFailure = { error = failText(it, "Couldn't restore the collection", onSessionExpired) })
        }
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item(key = "col-suggestions") { SuggestionsPanel(api, palette, suggestions, suggestionError, reload, onSessionExpired) }
        val (shown, hidden) = splitCollections(collections.orEmpty())
        item(key = "col-title") { GroupHeading("Collections", palette, Modifier.padding(bottom = 8.dp)) }
        if (loadError.isNotEmpty()) item(key = "col-error") { Box(Modifier.padding(bottom = 12.dp)) { LoadError(loadError, palette, reload) } }
        item(key = "col-create") {
            Column(Modifier.groupSlice(first = true, last = false, palette)) {
                ActionRow("New collection", Icons.Filled.Add, palette, modifier = Modifier.opens(making), trailing = { OpenIcon(making, palette) }) { making = !making }
                if (making) FormUnderRow {
                    LanternField(
                        value = name, onValueChange = { name = it.take(COLLECTION_NAME_MAX) }, singleLine = true,
                        label = { Text("Collection name") }, modifier = Modifier.fillMaxWidth(),
                    )
                    LanternCheckRow(shareAll, { shareAll = it }, Modifier.fillMaxWidth()) {
                        Text("Share with all families", color = palette.ink, fontSize = 14.sp)
                    }
                    LanternButton(enabled = clean != null && !busy, onClick = { create() }) { Text("Create") }
                }
                if (error.isNotEmpty()) Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { ErrorText(error, palette) }
            }
        }
        if (shown.isEmpty()) item(key = "col-none") {
            val text = if (collections == null) { if (loadError.isEmpty()) "Loading…" else "Nothing to show." } else "No collections yet."
            RowNote(text, last = true, palette)
        }
        itemsIndexed(shown, key = { _, c -> "col-${c.key}" }) { i, c ->
            CollectionRow(c, palette, Modifier.groupSlice(first = false, last = i == shown.lastIndex, palette).clickable(role = Role.Button) { onOpen(c.key) }) {
                SourcePill(c.source, palette)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
            }
        }
        if (hidden.isNotEmpty()) {
            item(key = "col-hidden-title") { GroupHeading("Hidden", palette, Modifier.padding(top = 24.dp, bottom = 8.dp)) }
            itemsIndexed(hidden, key = { _, c -> "col-hidden-${c.key}" }) { i, c ->
                CollectionRow(c, palette, Modifier.groupSlice(first = i == 0, last = i == hidden.lastIndex, palette).clickable(role = Role.Button) { onOpen(c.key) }) {
                    RowButton("Restore", c.name, palette.accentInk) { restore(c) }
                }
            }
        }
    }
}

@Composable
private fun CollectionRow(c: AdminCollection, palette: LanternPalette, modifier: Modifier, trailing: @Composable () -> Unit) {
    CoverRow(c.thumbUrl ?: c.coverUrl, c.name, countText(c.cards.size, "card"), palette, modifier, trailing)
}

/** Text in place of a group's rows. */
@Composable
private fun RowNote(text: String, last: Boolean, palette: LanternPalette) {
    Text(text, color = palette.muted, fontSize = 13.sp, modifier = Modifier.groupSlice(first = false, last = last, palette).padding(16.dp))
}

/** A row's own small button. Many rows have the same one, so it reads out with the row's name. */
@Composable
private fun RowButton(label: String, name: String, color: Color, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(enabled = enabled, onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(label, color = color, modifier = Modifier.clearAndSetSemantics { contentDescription = "$label $name" })
    }
}

/** What opens under an [ActionRow]. */
@Composable
private fun FormUnderRow(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

private fun Modifier.opens(open: Boolean): Modifier = semantics { stateDescription = if (open) "Expanded" else "Collapsed" }

@Composable
private fun OpenIcon(open: Boolean, palette: LanternPalette) {
    Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
}

/** Waiting AI suggestions (web `Suggestions`): ask for more, tick the cards to keep, accept or reject. */
@Composable
private fun SuggestionsPanel(
    api: LanternApi,
    palette: LanternPalette,
    list: List<CollectionSuggestion>?,
    loadError: String,
    reload: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var status by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val ai = LocalAiTools.current.of(AiFeature.TEXT)
    // The "2 new suggestions" note is stale once any is accepted or rejected.
    var seen by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(list?.size) {
        val now = list?.size
        val before = seen
        if (before != null && now != null && now < before) status = ""
        if (now != null) seen = now
    }

    fun ask() {
        scope.launch {
            asking = true
            status = "Asking the AI. This can take a minute."
            api.askAiForSuggestions().fold(
                onSuccess = { status = it; reload() },
                onFailure = { status = failText(it, "Couldn't ask the AI", onSessionExpired) },
            )
            asking = false
        }
    }

    val failed = status.isEmpty() && loadError.isNotEmpty()
    // One row while there is nothing to look at, and the suggestions below it once there are.
    SettingsSection("Suggestions", palette, listOf {
        ActionRow(
            title = if (list.isNullOrEmpty()) "Suggest collections" else "Suggest more",
            icon = Icons.Outlined.AutoAwesome,
            palette = palette,
            hint = when {
                status.isNotEmpty() -> status
                failed -> loadError
                !ai.ready -> aiBlockedText(ai, "Needs the AI set up first")
                list == null -> "Loading…"
                list.isEmpty() -> "Asks the AI. No suggestions right now."
                else -> "${countText(list.size, "suggestion")} to look at"
            },
            hintIsError = failed,
            enabled = !asking && ai.ready,
            trailing = { if (ai.off) AiSetupLink(ai, palette) },
            onClick = { ask() },
        )
        list.orEmpty().forEach { s ->
            key(s.id) {
                HorizontalDivider(color = palette.alt)
                SuggestionCard(api, palette, s, reload, onSessionExpired)
            }
        }
    })
}

@Composable
private fun SuggestionCard(api: LanternApi, palette: LanternPalette, s: CollectionSuggestion, reload: () -> Unit, onSessionExpired: () -> Unit) {
    var name by remember { mutableStateOf(s.collectionName) }
    var skipped by remember { mutableStateOf<Set<String>>(emptySet()) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val isNew = s.kind == "new_collection"
    val finalName = if (isNew) cleanCollectionName(name) else s.collectionName

    fun decide(failure: String, work: suspend () -> Result<Unit>) {
        scope.launch {
            busy = true; error = ""
            work().fold(onSuccess = { reload() }, onFailure = { error = failText(it, failure, onSessionExpired) })
            busy = false
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Column(modifier = Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (isNew) {
                Text("New collection", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                LanternField(
                    value = name, onValueChange = { name = it.take(COLLECTION_NAME_MAX) }, singleLine = true,
                    label = { Text("Collection name") }, modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text("Add to ${s.collectionName}", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
            if (s.reason.isNotBlank()) Text(s.reason, color = palette.muted, fontSize = 13.sp, lineHeight = 18.sp)
        }
        s.cards.forEach { b ->
            val keep = b.slug !in skipped
            BookRow(b, palette, Modifier.heightIn(min = 48.dp).toggleable(value = keep, role = Role.Checkbox) { skipped = toggled(skipped, b.slug) }) {
                Checkbox(checked = keep, onCheckedChange = null)
            }
        }
        Row(modifier = Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LanternButton(enabled = !busy && finalName != null, onClick = {
                decide("Couldn't accept the suggestion") { api.acceptSuggestion(s.id, suggestionSlugs(s, skipped), if (isNew) finalName else null) }
            }) { Text("Accept") }
            TextButton(enabled = !busy, onClick = { decide("Couldn't reject the suggestion") { api.rejectSuggestion(s.id) } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Reject") }
        }
        if (error.isNotEmpty()) Box(Modifier.padding(horizontal = 16.dp)) { ErrorText(error, palette) }
    }
}

/**
 * One collection: its picture and name, then a group for what can be changed, a group with its cards, and the actions
 * that undo or delete at the end. Adding cards has a page of its own.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CollectionDetail(
    key: String,
    collection: AdminCollection,
    library: List<CollectionBook>,
    api: LanternApi,
    palette: LanternPalette,
    notice: String,
    onKeyChange: (String?) -> Unit,
    reload: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val c = collection
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var error by remember(key) { mutableStateOf(notice) }
    var busy by remember(key) { mutableStateOf(false) }
    var renaming by remember(key) { mutableStateOf(false) }
    var name by remember(key) { mutableStateOf(c.name) }
    var adding by rememberSaveable(key) { mutableStateOf(false) }
    var query by remember(key) { mutableStateOf("") }
    var picked by remember(key) { mutableStateOf<Set<String>>(emptySet()) }
    var allCards by remember(key) { mutableStateOf(false) }
    var asking by remember(key) { mutableStateOf(false) }
    var askResult by remember(key) { mutableStateOf("") }
    var askFailed by remember(key) { mutableStateOf(false) }
    var confirmDelete by remember(key) { mutableStateOf(false) }
    var newArt by remember(key) { mutableStateOf<Uri?>(null) }
    var newArtMime by remember(key) { mutableStateOf<String?>(null) }
    var aiOpen by remember(key) { mutableStateOf(false) }
    val aiTools = LocalAiTools.current
    val textAi = aiTools.of(AiFeature.TEXT)
    val pictureAi = aiTools.of(AiFeature.PICTURES)

    fun run(failure: String, work: suspend () -> Result<Unit>) {
        scope.launch {
            busy = true; error = ""
            work().fold(onSuccess = { reload() }, onFailure = { error = failText(it, failure, onSessionExpired) })
            busy = false
        }
    }

    // Stored edits get a new key when an automatic collection is first changed.
    fun patch(failure: String, newName: String? = null, slugs: List<String>? = null) = run(failure) {
        api.updateCollection(c.key, newName, slugs).map { onKeyChange(it); picked = emptySet(); adding = false; renaming = false }
    }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val (mime, size) = pickedInfo(context, uri)
        error = artProblem(mime, size)
        newArt = if (error.isEmpty()) uri else null
        newArtMime = mime
    }
    fun artChanged(out: CollectionArtResult) { newArt = null; aiOpen = false; onKeyChange(out.key) }

    fun ask() {
        scope.launch {
            asking = true; askFailed = false; askResult = "Asking the AI. This can take a minute."
            api.askAiForSuggestions(c.key).fold(
                onSuccess = { askResult = it; reload() },
                onFailure = { askFailed = true; askResult = failText(it, "Couldn't ask the AI", onSessionExpired) },
            )
            asking = false
        }
    }

    if (adding) {
        AddCardsPage(
            c, library, query, { query = it }, picked, { picked = toggled(picked, it) }, busy, error, palette,
            onAdd = { patch("Couldn't add the cards", slugs = slugsWithAdded(c.slugs, picked)) },
            onBack = { adding = false; error = "" },
        )
        return
    }

    val cleanName = cleanCollectionName(name)
    val details = buildList<@Composable ColumnScope.() -> Unit> {
        add {
            ActionRow("Rename", Icons.Outlined.Edit, palette, modifier = Modifier.opens(renaming), trailing = { OpenIcon(renaming, palette) }) {
                renaming = !renaming
                name = c.name
            }
            if (renaming) FormUnderRow {
                LanternField(
                    value = name, onValueChange = { name = it.take(COLLECTION_NAME_MAX) }, singleLine = true,
                    label = { Text("Collection name") }, modifier = Modifier.fillMaxWidth(),
                )
                LanternButton(enabled = !busy && cleanName != null && cleanName != c.name, onClick = { patch("Couldn't rename the collection", newName = cleanName) }) { Text("Save name") }
            }
        }
        add {
            ActionRow("Change art", Icons.Outlined.Image, palette, hint = "PNG, JPEG or WebP, up to 10 MB", enabled = !busy) { chooser.launch("image/*") }
        }
        if (pictureAi.state != AiState.NONE) add {
            ActionRow(
                "Make a picture with AI", Icons.Outlined.AutoAwesome, palette, hint = aiBlockedText(pictureAi, "Needs a picture service first"),
                enabled = !busy && pictureAi.ready, modifier = Modifier.opens(aiOpen),
                trailing = { if (pictureAi.off) AiSetupLink(pictureAi, palette) else OpenIcon(aiOpen, palette) },
            ) { aiOpen = !aiOpen }
            if (aiOpen && pictureAi.ready) FormUnderRow {
                AiArtPanel(
                    palette, onSessionExpired,
                    generate = { api.generateCollectionArt(c.key, it) },
                    apply = { api.applyCollectionArt(c.key, it) },
                    onApplied = { artChanged(it); reload() },
                    onCancel = { aiOpen = false },
                )
            }
        }
        if (c.customArt) add {
            ActionRow("Use automatic art", Icons.Filled.Refresh, palette, enabled = !busy) {
                run("Couldn't use the automatic art") { api.resetCollectionArt(c.key).map { artChanged(it) } }
            }
        }
        add { ShareWithRow(api, palette, ShareKind.COLLECTION, c.key, onSessionExpired) }
    }
    val last = buildList<@Composable ColumnScope.() -> Unit> {
        if (c.source == "auto_override") add {
            ActionRow("Reset to automatic", Icons.Filled.Refresh, palette, hint = "Undoes the changes made to this collection", enabled = !busy) {
                run("Couldn't reset the collection") { api.restoreCollection(c.key).map { onKeyChange(null) } }
            }
        }
        add { ActionRow("Delete collection", Icons.Outlined.Delete, palette, hint = "Cards stay in the library", enabled = !busy, danger = true) { confirmDelete = true } }
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item(key = "cd-back") { TextButton(onClick = { onKeyChange(null) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to Collections") } }
        item(key = "cd-head") {
            Column(modifier = Modifier.padding(top = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    AsyncImage(
                        model = newArt ?: c.thumbUrl ?: c.coverUrl,
                        contentDescription = if (newArt != null) "New collection art, not saved yet" else "Current collection art",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.width(96.dp).height(152.dp).clip(RoundedCornerShape(12.dp)).background(palette.alt),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            c.name, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, lineHeight = 26.sp, fontFamily = HeadingFont,
                            modifier = Modifier.semantics { heading() },
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(countText(c.cards.size, "card"), color = palette.muted, fontSize = 14.sp)
                            SourcePill(c.source, palette)
                        }
                        val file = newArt
                        if (file != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                            LanternButton(enabled = !busy, onClick = {
                                run("The picture could not be saved. Try again.") {
                                    api.uploadCollectionArt(context, c.key, file, newArtMime ?: "image/jpeg").map { artChanged(it) }
                                }
                            }) { Text(if (busy) "Saving…" else "Save art") }
                            TextButton(enabled = !busy, onClick = { newArt = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                        }
                    }
                }
                ErrorText(error, palette)
            }
        }
        item(key = "cd-details") { ActionGroup(palette, details) }
        item(key = "cd-cards-title") { GroupHeading("Cards", palette, Modifier.padding(top = 24.dp, bottom = 8.dp)) }
        item(key = "cd-add") {
            Box(Modifier.groupSlice(first = true, last = false, palette)) {
                ActionRow(
                    "Add cards", Icons.Filled.Add, palette, hint = if (picked.isEmpty()) "" else "${countText(picked.size, "card")} picked, not added yet",
                    trailing = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp)) },
                ) { adding = true; error = "" }
            }
        }
        item(key = "cd-ask") {
            Box(Modifier.groupSlice(first = false, last = false, palette)) {
                ActionRow(
                    "Ask AI for cards", Icons.Outlined.AutoAwesome, palette, hint = askResult.ifEmpty { aiBlockedText(textAi, "Needs the AI set up first") }.ifEmpty { "Its suggestions show on the Collections page" },
                    hintIsError = askFailed, enabled = !asking && textAi.ready,
                    trailing = { if (textAi.off) AiSetupLink(textAi, palette) },
                ) { ask() }
            }
        }
        val visible = if (allCards) c.cards else shortList(c.cards)
        val more = c.cards.size - visible.size
        if (c.cards.isEmpty()) item(key = "cd-cards-none") { RowNote("No cards in this collection.", last = true, palette) }
        itemsIndexed(visible, key = { _, b -> "cd-card-${b.slug}" }) { i, b ->
            BookRow(b, palette, Modifier.groupSlice(first = false, last = more == 0 && i == visible.lastIndex, palette)) {
                RowButton("Remove", b.title, palette.dangerInk, enabled = !busy) { patch("Couldn't remove the card", slugs = c.slugs.filter { it != b.slug }) }
            }
        }
        if (more > 0) item(key = "cd-cards-more") {
            Box(Modifier.groupSlice(first = false, last = true, palette).padding(horizontal = 4.dp, vertical = 4.dp)) {
                TextButton(onClick = { allCards = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Show $more more") }
            }
        }
        item(key = "cd-last") { Box(Modifier.padding(top = 24.dp)) { ActionGroup(palette, last) } }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this collection?") },
            text = { Text("Cards stay in the library.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    run("Couldn't delete the collection") { api.deleteCollection(c.key).map { onKeyChange(null) } }
                }) { Text("Delete", color = palette.dangerInk) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/** Picking library cards for a collection: search, tick, and one button that stays in reach below the list. */
@Composable
private fun AddCardsPage(
    c: AdminCollection,
    library: List<CollectionBook>,
    query: String,
    onQuery: (String) -> Unit,
    picked: Set<String>,
    onToggle: (String) -> Unit,
    busy: Boolean,
    error: String,
    palette: LanternPalette,
    onAdd: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val addable = remember(library, c.slugs, query) { addableBooks(library, c.slugs, query) }
    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        LazyColumn(modifier = Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
            item(key = "add-head") {
                Column(modifier = Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to ${c.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    Text(
                        "Add cards", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, fontFamily = HeadingFont,
                        modifier = Modifier.padding(start = 4.dp).semantics { heading() },
                    )
                    LanternField(
                        value = query, onValueChange = onQuery, singleLine = true, label = { Text("Search titles and authors") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = palette.muted) }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (addable.isEmpty()) item(key = "add-none") { EmptyNote("No other cards match.", palette) }
            itemsIndexed(addable, key = { _, b -> "add-${b.slug}" }) { i, b ->
                val on = b.slug in picked
                BookRow(
                    b, palette,
                    Modifier.groupSlice(first = i == 0, last = i == addable.lastIndex, palette).toggleable(value = on, role = Role.Checkbox) { onToggle(b.slug) },
                ) { Checkbox(checked = on, onCheckedChange = null, modifier = Modifier.padding(horizontal = 8.dp)) }
            }
        }
        if (picked.isNotEmpty()) {
            HorizontalDivider(color = palette.border)
            if (error.isNotEmpty()) Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) { ErrorText(error, palette) }
            LanternButton(
                enabled = !busy, onClick = onAdd,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).heightIn(min = 48.dp),
            ) { Text(if (busy) "Adding…" else "Add ${countText(picked.size, "card")}") }
        }
    }
}
