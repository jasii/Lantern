package app.lantern.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The type and size of a picture the person chose; null where the device doesn't say. */
internal fun pickedInfo(context: Context, uri: Uri): Pair<String?, Long?> {
    val type = context.contentResolver.getType(uri)
    var size: Long? = null
    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst() && !c.isNull(0)) size = c.getLong(0)
    }
    return type to size
}

/**
 * Edit a card, full screen, for the server admin (the web `CardInfo` edit form): details, picture, AI picture and
 * track titles and icons. Pictures and icons save at once; details and track titles save with Save.
 * Closes with the card as it is now, or null when nothing changed.
 */
@Composable
fun CardEditor(
    card: LanternCard,
    api: LanternApi,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    /** Copies the card, to rearrange an original; null when this person can't add cards. */
    onDuplicate: (() -> Unit)? = null,
    onClose: (LanternCard?) -> Unit,
) {
    var current by remember { mutableStateOf(card) }
    var changed by remember { mutableStateOf(false) }
    val before = remember(card.slug) { draftOf(card) }
    var draft by remember { mutableStateOf(before) }
    var trackDraft by remember { mutableStateOf(trackDraftOf(card)) }
    // The tracks by the numbers the server knows, in the order they are to be saved in.
    var order by remember { mutableStateOf(card.tracks.map { it.num }) }
    var unlocked by remember { mutableStateOf(false) }
    var savingOrder by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<LanternTrack?>(null) }
    var facets by remember { mutableStateOf(CardFacets()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    // Only suggestions: the form works without them.
    LaunchedEffect(Unit) { api.fetchCardFacets().onSuccess { facets = it } }

    fun applyEdit(edit: EditedCard) {
        current = current.withEdit(edit)
        changed = true
    }

    fun close() = onClose(if (changed) current else null)

    fun save() {
        val problem = draftProblem(draft)
        if (problem.isNotEmpty()) { error = problem; return }
        scope.launch {
            busy = true; error = ""
            val details = editBody(before, draft)
            val titles = trackTitleChanges(current, trackDraft)
            if (details.isNotEmpty()) {
                api.saveCardDetails(card.slug, details)
                    .onSuccess { applyEdit(it) }
                    .onFailure { error = failText(it, "Couldn't save the details", onSessionExpired); busy = false; return@launch }
            }
            if (titles.isNotEmpty()) {
                api.saveTrackTitles(card.slug, titles)
                    .onSuccess { applyEdit(it) }
                    .onFailure { error = failText(it, "Couldn't save the track titles", onSessionExpired); busy = false; return@launch }
            }
            val saved = current.tracks.map { it.num }
            if (order != saved) {
                savingOrder = true
                val result = api.saveTrackOrder(card.slug, order, current.tracksChangedAt)
                savingOrder = false
                result
                    .onSuccess {
                        current = current.withOrder(it, order); changed = true
                        order = current.tracks.map { t -> t.num }
                        trackDraft = trackDraftOf(current)
                    }
                    .onFailure { error = "The new order was not saved. " + failText(it, "Try again.", onSessionExpired); busy = false; return@launch }
            }
            busy = false
            close()
        }
    }

    Dialog(onDismissRequest = { if (!busy) close() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenDialogWindow()
        Surface(modifier = Modifier.fillMaxSize(), color = palette.bg) {
            Column(modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(enabled = !busy, onClick = { close() }) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = palette.ink)
                    }
                    Text("Edit details", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, fontFamily = HeadingFont, modifier = Modifier.weight(1f))
                    // In the header like the child editor: a bottom bar can fall below the screen edge.
                    Button(
                        enabled = !busy, onClick = { save() }, shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accentFill, contentColor = palette.onAccent),
                    ) { Text(if (busy) "Saving…" else "Save", fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.width(8.dp))
                }
                if (savingOrder) Text(
                    "Saving the new order…", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
                val byNum = current.tracks.associateBy { it.num }
                val rows = order.mapNotNull { byNum[it] }
                val listState = rememberLazyListState()
                val drag = rememberDragReorder(listState)
                drag.ids = rows.map { "track-${it.num}" }
                drag.onMove = { from, to -> order = reorder(order, from, to) }
                // Only looked at between drags: a head that grows mid-drag pushes the rows out from under the finger.
                val moved = remember(drag.dragged, order.takeIf { drag.dragged == null }, current) { order != current.tracks.map { it.num } }
                fun moveActions(at: Int): List<CustomAccessibilityAction> = listOfNotNull(
                    CustomAccessibilityAction("Move up") { order = reorder(order, at, at - 1); true }.takeIf { at > 0 },
                    CustomAccessibilityAction("Move down") { order = reorder(order, at, at + 1); true }.takeIf { at < order.lastIndex },
                )
                // Wide enough for this card's longest number at any font size, so the fields line up.
                val digits = rows.size.toString().length
                val numberWidth = with(LocalDensity.current) { (digits * 9 + 1).sp.toDp() }
                LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp)) {
                    item(key = "edit-top") {
                        // A picture being chosen or made is not lost by scrolling down to the tracks.
                        KeepComposed()
                        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            EditGroup("Details", palette) {
                                EditField(draft.title, { draft = draft.copy(title = it.take(200)) }, "Title", palette, enabled = !busy)
                                EditField(draft.author, { draft = draft.copy(author = it.take(200)) }, "Author", palette, enabled = !busy)
                                SuggestField("Category", draft.category, mergeOptions(facets.categories), null, busy, palette) { draft = draft.copy(category = it.take(200)) }
                                EditField(draft.age, { draft = draft.copy(age = it.take(200)) }, "Age", palette, enabled = !busy, placeholder = "4-7")
                                SuggestField("Language", draft.language, mergeOptions(facets.languages, COMMON_LANGUAGES), "English", busy, palette) { draft = draft.copy(language = it.take(200)) }
                                EditField(draft.description, { draft = draft.copy(description = it.take(5000)) }, "Description", palette, enabled = !busy, singleLine = false, minLines = 4, maxLines = 10)
                            }

                            ArtControls(current, api, palette, onSessionExpired, ::applyEdit)
                        }
                    }
                    if (rows.isNotEmpty()) item(key = "tracks-head") {
                        TracksHead(
                            current, palette, unlocked = unlocked, moved = moved, busy = busy,
                            onUnlock = { unlocked = !unlocked }, onReset = { order = current.tracks.map { it.num } },
                            onDuplicate = onDuplicate?.let { copy -> { close(); copy() } },
                        )
                    }
                    itemsIndexed(rows, key = { _, t -> "track-${t.num}" }) { at, t ->
                        val id = "track-${t.num}"
                        TrackRow(
                            track = t, position = at + 1, value = trackDraft[t.num] ?: t.title, numberWidth = numberWidth, busy = busy, palette = palette,
                            onValue = { trackDraft = trackDraft + (t.num to it) }, onIcon = { picking = t },
                            modifier = drag.row(id).groupSlice(first = false, last = at == rows.lastIndex, palette)
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            handle = if (unlocked && canRearrange(current)) drag.handle(id).takeIf { !busy } ?: Modifier else null,
                            actions = { if (busy) emptyList() else moveActions(at) },
                        )
                    }
                    item(key = "edit-end") {
                        Column(Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                            if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
    picking?.let { track ->
        val context = LocalContext.current
        IconPicker(
            trackTitle = track.title, canRemove = canRemoveIcon(current, track), api = api, palette = palette, onSessionExpired = onSessionExpired,
            apply = { choice ->
                when (choice) {
                    is IconChoice.Library -> api.setTrackIcon(card.slug, track.num, choice.id)
                    is IconChoice.Upload -> api.uploadTrackIcon(context, card.slug, track.num, choice.uri)
                    IconChoice.Remove -> api.clearTrackIcon(card.slug, track.num)
                }.map { applyEdit(it) }
            },
            onDone = { picking = null }, onClose = { picking = null },
            removeLabel = if (current.isAbs()) "No icon" else "Use the original icon",
        )
    }
}

/** The top of the Tracks group: whether the order is locked, and how to change it. */
@Composable
private fun TracksHead(
    card: LanternCard,
    palette: LanternPalette,
    unlocked: Boolean,
    moved: Boolean,
    busy: Boolean,
    onUnlock: () -> Unit,
    onReset: () -> Unit,
    onDuplicate: (() -> Unit)?,
) {
    Column(
        Modifier.groupSlice(first = true, last = false, palette).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Tracks", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, fontFamily = HeadingFont)
        if (canRearrange(card)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (unlocked) Icons.Outlined.LockOpen else Icons.Outlined.Lock, contentDescription = null, tint = palette.muted, modifier = Modifier.size(20.dp))
                Text("Track order", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                TextButton(enabled = !busy, onClick = onUnlock, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (unlocked) "Lock" else "Unlock", color = palette.accentInk, fontWeight = FontWeight.Bold)
                }
            }
            if (unlocked || moved) Text(if (moved) "Pictures that show a number are updated when you save" else "Drag the handles to change the order", color = palette.muted, fontSize = 13.sp)
            if (moved) TextButton(enabled = !busy, onClick = onReset, contentPadding = PaddingValues(end = 12.dp), modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Reset order", color = palette.accentInk)
            }
        } else if (needsCopyToRearrange(card) && onDuplicate != null) {
            Text("To change the order, duplicate this card first.", color = palette.muted, fontSize = 13.sp)
            TextButton(enabled = !busy, onClick = onDuplicate, contentPadding = PaddingValues(end = 12.dp), modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Duplicate", color = palette.accentInk, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** A text field with the library's own values (and a few common ones) offered under it as chips. */
@Composable
internal fun SuggestField(
    label: String,
    value: String,
    options: List<String>,
    placeholder: String?,
    disabled: Boolean,
    palette: LanternPalette,
    onChange: (String) -> Unit,
) {
    val suggestions = suggestionsFor(options, value)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        EditField(value, onChange, label, palette, enabled = !disabled, placeholder = placeholder)
        if (suggestions.isNotEmpty() && !disabled) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(suggestions, key = { it }) { option ->
                    SuggestionChip(
                        onClick = { onChange(option) },
                        label = { Text(option, color = palette.accentInk, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) },
                        shape = RoundedCornerShape(50),
                        colors = SuggestionChipDefaults.suggestionChipColors(containerColor = palette.alt),
                        border = null,
                    )
                }
            }
        }
    }
}

/** A text field in the app's colours: warm border, accent when focused. */
@Composable
internal fun EditField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    palette: LanternPalette,
    enabled: Boolean = true,
    placeholder: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
) {
    LanternField(
        value = value, onValueChange = onChange, enabled = enabled, singleLine = singleLine, minLines = minLines, maxLines = maxLines,
        label = { Text(label) }, placeholder = placeholder?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun EditGroup(title: String, palette: LanternPalette, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(palette.surface).border(1.dp, palette.border, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, fontFamily = HeadingFont)
        content()
    }
}

/** The card's picture with Change art (choose, preview, upload), Use automatic art, and Make a picture with AI. */
@Composable
private fun ArtControls(
    card: LanternCard,
    api: LanternApi,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onEdited: (EditedCard) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf<Uri?>(null) }
    var pickedMime by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var aiOpen by remember { mutableStateOf(false) }
    val ai = LocalAiTools.current.of(AiFeature.PICTURES)

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val (mime, size) = pickedInfo(context, uri)
        val problem = artProblem(mime, size)
        error = problem
        picked = if (problem.isEmpty()) uri else null
        pickedMime = mime
    }

    fun run(failure: String, work: suspend () -> Result<EditedCard>) {
        scope.launch {
            busy = true; error = ""
            work().onSuccess { onEdited(it); picked = null }.onFailure { error = failText(it, failure, onSessionExpired) }
            busy = false
        }
    }

    EditGroup("Card art", palette) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
            AsyncImage(
                model = picked ?: card.displayCoverUrl(),
                contentDescription = if (picked != null) "New card art, not saved yet" else "Current card art",
                contentScale = ContentScale.Fit,
                modifier = Modifier.width(110.dp).height(174.dp).clip(RoundedCornerShape(14.dp)).background(palette.alt),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val file = picked
                if (file != null) {
                    Button(modifier = Modifier.fillMaxWidth(), enabled = !busy, shape = RoundedCornerShape(14.dp), onClick = {
                        run("The picture could not be saved. Try again.") { api.uploadCardArt(context, card.slug, file, pickedMime ?: "image/jpeg") }
                    }) { Text(if (busy) "Saving…" else "Save art", fontWeight = FontWeight.Bold) }
                    TextButton(enabled = !busy, onClick = { picked = null; error = "" }) { Text("Cancel") }
                } else if (!aiOpen) {
                    FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, shape = RoundedCornerShape(14.dp), onClick = { chooser.launch("image/*") }) { Text("Change art", fontWeight = FontWeight.Bold) }
                    FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, shape = RoundedCornerShape(14.dp), onClick = {
                        run("Couldn't use the automatic art") { api.resetCardArt(card.slug) }
                    }) { Text("Use automatic art", fontWeight = FontWeight.Bold) }
                    if (ai.state != AiState.NONE) FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !busy && ai.ready, shape = RoundedCornerShape(14.dp), onClick = { aiOpen = true }) {
                        Text("Make a picture with AI", fontWeight = FontWeight.Bold)
                    }
                    if (ai.off) {
                        Hint(ai.problem, palette)
                        AiSetupLink(ai, palette)
                    }
                }
            }
        }
        if (aiOpen) {
            AiArtPanel(palette, onSessionExpired, generate = { api.generateCardArt(card.slug, it) }, apply = { api.applyCardArt(card.slug, it) }, onApplied = { onEdited(it); aiOpen = false }, onCancel = { aiOpen = false })
        }
        Text("PNG, JPEG or WebP, up to 10 MB.", color = palette.muted, fontSize = 12.sp)
        if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
    }
}

private val ArtPreviewSaver = listSaver<ArtPreview?, String>(
    save = { if (it == null) emptyList() else listOf(it.previewId, it.url) },
    restore = { it.takeIf { kept -> kept.size == 2 }?.let { kept -> ArtPreview(kept[0], kept[1]) } },
)

/** The picture-making panel: progress, the new picture, and its buttons (web `AiArtMaker`). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> AiArtPanel(
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    generate: suspend (extra: String) -> Result<ArtPreview>,
    apply: suspend (previewId: String) -> Result<T>,
    onApplied: (T) -> Unit,
    onCancel: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // A finished picture took minutes to make: turning the phone keeps it.
    var preview by rememberSaveable(stateSaver = ArtPreviewSaver) { mutableStateOf(null) }
    var working by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var extra by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    // Which request is the current one: a late answer from a cancelled or repeated one is dropped.
    var run by remember { mutableStateOf(0) }

    fun make() {
        val mine = ++run
        scope.launch {
            working = true; error = ""
            generate(extra)
                .onSuccess { if (run == mine) preview = it }
                .onFailure { if (run == mine) error = failText(it, "Couldn't make a picture", onSessionExpired) }
            if (run == mine) working = false
        }
    }

    fun use() {
        val chosen = preview ?: return
        val mine = ++run
        scope.launch {
            working = true; applying = true; error = ""
            apply(chosen.previewId)
                .onSuccess { if (run == mine) onApplied(it) }
                .onFailure { if (run == mine) { error = failText(it, "Couldn't use this picture", onSessionExpired); working = false; applying = false } }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (working) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.accent)
                Text("Making a picture. This can take a few minutes.", color = palette.muted, fontSize = 13.sp)
            }
        }
        val shown = preview
        if (shown != null && !working) {
            AsyncImage(
                model = shown.url, contentDescription = "New card art, not saved yet", contentScale = ContentScale.Fit,
                modifier = Modifier.width(160.dp).height(254.dp).clip(RoundedCornerShape(12.dp)).background(palette.alt),
            )
        }
        LanternField(
            value = extra, onValueChange = { extra = it.take(500) }, singleLine = true, enabled = !working,
            label = { Text(if (preview != null) "Change something? (optional)" else "Anything to add? (optional)") },
            placeholder = { Text("For example, a red scarf") }, modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            if (preview != null && !working) Button(onClick = { use() }, shape = RoundedCornerShape(14.dp)) { Text("Use this picture", fontWeight = FontWeight.Bold) }
            FilledTonalButton(enabled = !working, onClick = { make() }, shape = RoundedCornerShape(14.dp)) {
                Text(if (preview != null) "Try again" else "Make picture", fontWeight = FontWeight.Bold)
            }
            TextButton(enabled = !applying, onClick = { run++; onCancel() }) { Text("Cancel") }
        }
        if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
    }
}

/**
 * One track of the list, numbered by its [position], with "Reset" under the field while it holds something else than the
 * track's own title, and a drag [handle] while the order is unlocked.
 */
@Composable
private fun TrackRow(
    track: LanternTrack,
    position: Int,
    value: String,
    numberWidth: Dp,
    busy: Boolean,
    palette: LanternPalette,
    onValue: (String) -> Unit,
    onIcon: () -> Unit,
    modifier: Modifier,
    handle: Modifier?,
    actions: () -> List<CustomAccessibilityAction>,
) {
    val original = track.originalTitle ?: track.title
    val gap = 8.dp
    Column(modifier) {
        TrackTitleRow(
            num = position, numberWidth = numberWidth, value = value, onValue = onValue, placeholder = original, enabled = !busy,
            fieldName = "Title of track $position", iconNum = track.num, iconUrl = track.iconUrl,
            iconName = "Change icon for ${track.title}", onIcon = onIcon, palette = palette,
            trailing = handle?.let { grip ->
                {
                    // Narrow, so the name keeps its room.
                    Box(
                        Modifier.size(width = 32.dp, height = 48.dp).then(grip)
                            .semantics { contentDescription = "Move track $position, ${track.title}"; customActions = actions() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Default.DragHandle, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
                    }
                }
            },
        )
        if (canResetTitle(track, value)) {
            TextButton(
                enabled = !busy, onClick = { onValue(original) }, contentPadding = PaddingValues(end = 12.dp),
                modifier = Modifier.padding(start = numberWidth + gap).heightIn(min = 48.dp)
                    .semantics { contentDescription = "Reset title of track $position" },
            ) { Text("Reset") }
        }
    }
}

/** A track's number, its name to edit, and its icon with a pencil badge, which is the button to change it. */
@Composable
internal fun TrackTitleRow(
    num: Int,
    numberWidth: Dp,
    value: String,
    onValue: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    /** Said to screen readers for the field and for the icon. */
    fieldName: String,
    iconName: String,
    iconNum: Int,
    iconUrl: String?,
    onIcon: () -> Unit,
    palette: LanternPalette,
    fieldModifier: Modifier = Modifier,
    /** After the icon, in the same row. */
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            num.toString(), color = palette.muted, fontWeight = FontWeight.Bold, fontSize = 14.sp,
            textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.widthIn(min = numberWidth),
        )
        LanternField(
            value = value,
            // A title is one line, though a long one wraps.
            onValueChange = { onValue(it.replace('\n', ' ').take(200)) },
            enabled = enabled, maxLines = 3,
            placeholder = { Text(placeholder, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            modifier = Modifier.weight(1f).then(fieldModifier).semantics { contentDescription = fieldName },
        )
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
                .clickable(enabled = enabled, role = Role.Button, onClick = onIcon)
                .semantics { contentDescription = iconName },
        ) {
            TrackIconChip(iconNum, iconUrl, palette, Modifier.align(Alignment.Center).clearAndSetSemantics {})
            Box(
                Modifier.align(Alignment.BottomEnd).size(18.dp).clip(CircleShape).background(palette.accentFill).border(1.dp, palette.surface, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Edit, contentDescription = null, tint = palette.onAccent, modifier = Modifier.size(12.dp))
            }
        }
        trailing?.invoke()
    }
}

/** What was chosen in the [IconPicker]: an icon from the library, a PNG from the phone, or no chosen icon. */
internal sealed class IconChoice {
    data class Library(val id: String, val url: String) : IconChoice()
    data class Upload(val uri: Uri) : IconChoice()
    object Remove : IconChoice()
}

/**
 * A dialog to pick a track's icon from the icon library, upload a PNG, or remove the icon (web `IconPicker`).
 * [apply] does something with the choice (save it now, or keep it for later); the dialog closes through [onDone] when it succeeds.
 */
@Composable
internal fun IconPicker(
    trackTitle: String,
    canRemove: Boolean,
    api: LanternApi,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    apply: suspend (IconChoice) -> Result<Unit>,
    onDone: () -> Unit,
    onClose: () -> Unit,
    removeLabel: String = "No icon",
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val search = rememberIconSearch(onSessionExpired) { q, page -> api.fetchIcons(q, page) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    fun choose(failure: String, choice: IconChoice) {
        scope.launch {
            busy = true; error = ""
            apply(choice).onSuccess { onDone() }.onFailure { error = failText(it, failure, onSessionExpired); busy = false }
        }
    }

    val upload = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val (mime, size) = pickedInfo(context, uri)
        val problem = iconProblem(mime, size)
        if (problem.isNotEmpty()) { error = problem; return@rememberLauncherForActivityResult }
        choose("The picture could not be saved. Try again.", IconChoice.Upload(uri))
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Choose an icon for $trackTitle", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IconLibrary(search, palette, enabled = !busy, onPick = { choose("Couldn't set the icon", IconChoice.Library(it.id, it.url)) }) {
                    TextButton(enabled = !busy, onClick = { upload.launch("image/png") }) { Text("Upload your own") }
                }
                if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
                if (canRemove) TextButton(enabled = !busy, onClick = { choose("Couldn't remove the icon", IconChoice.Remove) }) { Text(removeLabel) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Cancel") } },
    )
}
/** A search of an icon library: what is typed, the icons loaded so far, and "Load more". */
internal class IconSearch {
    var typed by mutableStateOf("")
    // One request at a time: a new search is page 1, "Load more" is the next page, retry asks again.
    var req by mutableStateOf(Triple("", 1, 0))
    var results by mutableStateOf(IconResults())
    var loading by mutableStateOf(true)
    var error by mutableStateOf("")
}

@Composable
internal fun rememberIconSearch(onSessionExpired: () -> Unit, fetch: suspend (String, Int) -> Result<IconPage>): IconSearch {
    val search = remember { IconSearch() }
    LaunchedEffect(search.typed) {
        if (search.typed.trim() != search.req.first) {
            delay(SEARCH_DELAY_MS)
            search.req = Triple(search.typed.trim(), 1, search.req.third)
        }
    }
    LaunchedEffect(search.req) {
        val req = search.req
        search.loading = true; search.error = ""
        fetch(req.first, req.second)
            .onSuccess { search.results = addPage(search.results, req.second, it) }
            .onFailure { search.error = failText(it, "Couldn't load the icons", onSessionExpired) }
        search.loading = false
    }
    return search
}

/** The search box and the grid of pictures; [actions] sit beside "Load more". */
@Composable
internal fun IconLibrary(
    search: IconSearch,
    palette: LanternPalette,
    enabled: Boolean,
    onPick: (LibraryIcon) -> Unit,
    cell: Dp = 44.dp,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val results = search.results
    LanternField(
        value = search.typed, onValueChange = { search.typed = it }, singleLine = true, enabled = enabled,
        label = { Text("Search icons") }, modifier = Modifier.fillMaxWidth(),
    )
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = cell),
        modifier = Modifier.fillMaxWidth().height(220.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(results.items, key = { it.id }) { icon ->
            Box(
                modifier = Modifier.size(cell).iconTile(palette)
                    .clickable(enabled = enabled) { onPick(icon) },
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(model = icon.url, contentDescription = iconLabel(icon), filterQuality = FilterQuality.None, modifier = Modifier.size(32.dp))
            }
        }
    }
    Text(
        if (search.loading) "Loading…" else if (results.items.isNotEmpty()) "${results.items.size} of ${results.total} icons" else if (search.error.isEmpty()) "No icons found." else "",
        color = palette.muted, fontSize = 12.sp,
    )
    if (search.error.isNotEmpty()) {
        Text(search.error, color = palette.dangerInk, fontSize = 13.sp)
        if (results.items.isEmpty()) TextButton(onClick = { search.req = Triple(search.req.first, search.req.second, search.req.third + 1) }) { Text("Try again") }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (hasMore(results)) TextButton(enabled = !search.loading && enabled, onClick = { search.req = Triple(search.req.first, results.page + 1, search.req.third) }) { Text("Load more") }
        actions()
    }
}
