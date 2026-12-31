package app.lantern.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Linking a physical card to a book (phone). A parent taps a card the library doesn't know and gets a dialog, then a
 * searchable list of books, then a confirm step. The same steps start at the list when a parent changes a link.
 * Nothing here is logged, and the card itself is never written to. A parent can also name the original card ("Original
 * card"): typed, or read once from the card's own page (see NfcCardName.kt) while the parent links it.
 */

/**
 * An open linking flow: the card, whether the steps start at the book list (a change), and for an unknown card what the
 * first dialog offers. [link] is the tapped original card's full link, kept in memory only to hand it on to the original
 * app (only set when "Open in" is offered). [cardLink] is the same link kept for a parent who is linking the card, to
 * open the card's own page once for its name. [addLink] is the same link kept for the server admin's "Add to library".
 * None is ever saved or logged, and all are left out of [toString]. The link is sent to the Lantern server only when an
 * grown-up presses "Add to library". [openInLabel] is the other app's own label when "Open in" is offered (a parent, with a link,
 * the other app installed).
 */
data class NfcFlowState(
    val cardId: String,
    val startAtPicker: Boolean,
    val link: String? = null,
    val canLink: Boolean = true,
    val openInLabel: String? = null,
    val cardLink: String? = null,
    val addLink: String? = null,
) {
    override fun toString() = "NfcFlowState(cardId=$cardId, startAtPicker=$startAtPicker, canLink=$canLink)"
}

/**
 * What the confirm step knows about the original card's name: the text in its field, and a lookup that may still be
 * running. A lookup that ends after the dialog is saved is not lost: it fills the name in on the server if the parent
 * left the field blank.
 */
private class OriginalNameState(initial: String) {
    var text by mutableStateOf(initial)
    var looking by mutableStateOf(false)
    /** The parent typed in the field. */
    var touched = false
    var started = false
    /** The dialog is still on screen. */
    var open = true
    /** A save is in flight, or done. */
    var saving = false
    var saved = false
    /** The field was blank when the parent saved. */
    var savedBlank = false
    /** A name found while the save was in flight. */
    var found: String? = null
}

/**
 * The steps of linking [cardId] to a book. [startAtPicker] skips the "isn't in your library" dialog (changing a
 * link). [onSaved] gets the new links and the book; [onClose] is called when the parent backs out.
 *
 * The confirm step has an optional "Original card" field. [cardLink] (the tapped card's full link) lets the app read
 * the card's name from its own page once the parent presses "Link to a book"; the result prefills the field unless the
 * parent typed in it. [lookupScope] outlives the dialog, so a lookup still running when the parent saves can finish.
 *
 * [presetBook] starts at the confirm step with that book (a card held to the phone from a book's menu): the other button
 * is then "Cancel", which closes. [presetLink] is the card's existing link, whose play options and name are offered
 * again (emptying a name that came from it clears it), and [replaces] is the title of the book the card plays now.
 */
@Composable
fun NfcLinkFlow(
    cardId: String,
    startAtPicker: Boolean,
    cards: List<LanternCard>,
    palette: LanternPalette,
    api: LanternApi,
    onSaved: (NfcLinks, LanternCard) -> Unit,
    onClose: () -> Unit,
    onSessionExpired: () -> Unit,
    /** Whether the first dialog offers "Link to a book" (not when offline or the server is older). */
    canLink: Boolean = true,
    /** The other app's label when the first dialog offers to open the card there; [onOpenIn] does it. */
    openInLabel: String? = null,
    onOpenIn: () -> Unit = {},
    cardLink: String? = null,
    /** Set when the first dialog offers "Add to library". */
    onAdd: (() -> Unit)? = null,
    /** Said above "Add to library" when the card has to be approved first. */
    addNote: String? = null,
    lookupScope: CoroutineScope,
    presetBook: LanternCard? = null,
    presetLink: NfcLink? = null,
    replaces: String? = null,
) {
    var step by remember { mutableIntStateOf(if (presetBook != null) 2 else if (startAtPicker) 1 else 0) }
    var picked by remember { mutableStateOf(presetBook) }
    var start by remember { mutableStateOf(presetLink?.start ?: NfcStart.RESUME) }
    var loop by remember { mutableStateOf(presetLink?.loop ?: false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // A card whose own book is in the library already has a name; otherwise a parent's phone may look it up.
    val plan = remember {
        val ownTitle = cards.firstOrNull { it.cardId.isNotEmpty() && it.cardId == cardId }?.title ?: presetLink?.originalTitle
        nfcNamePlan(ownTitle, cardLink, true)
    }
    // A name that came with the existing link is cleared, not kept, when the parent empties the field.
    val clearsName = presetLink?.originalTitle != null
    val name = remember { OriginalNameState((plan as? NfcNamePlan.Known)?.title.orEmpty()) }
    DisposableEffect(Unit) {
        NfcTaps.linking = true
        onDispose { NfcTaps.linking = false; name.open = false }
    }
    fun beginLookup() {
        val link = cardLink
        if (plan !is NfcNamePlan.Lookup || link == null || name.started) return
        name.started = true
        name.looking = true
        val startedFor = api.signedInUserId
        lookupScope.launch {
            val found = lookUpCardName(link, cardId)
            name.looking = false
            when {
                found == null -> {}
                name.saved -> if (nfcLateFillAllowed(name.savedBlank, startedFor, api.signedInUserId)) api.fillNfcOriginalTitle(cardId, found)
                name.saving -> name.found = found
                name.open && !name.touched && name.text.isBlank() -> name.text = found
            }
        }
    }
    // Changing a link starts at the book list: the parent has already chosen to work on this card.
    LaunchedEffect(Unit) { if (startAtPicker || presetBook != null) beginLookup() }
    when (step) {
        0 -> AlertDialog(
            onDismissRequest = onClose,
            title = { Text(NFC_LINK_PROMPT_TITLE, fontWeight = FontWeight.Bold) },
            // Up to four buttons are stacked, so large text never squeezes them side by side; they scroll if need be.
            text = {
                Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.End) {
                    if (onAdd != null) {
                        if (addNote != null) Text(addNote, fontSize = 14.sp, modifier = Modifier.fillMaxWidth())
                        TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) { Text(ADD_TO_LIBRARY) }
                    }
                    if (canLink) {
                        TextButton(onClick = { beginLookup(); step = 1 }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Link to a book") }
                    }
                    if (openInLabel != null) {
                        TextButton(onClick = onOpenIn, modifier = Modifier.heightIn(min = 48.dp)) { Text(nfcOpenInLabel(openInLabel)) }
                    }
                    TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
                }
            },
            confirmButton = {},
        )
        1 -> NfcBookPicker(cards, palette, onPick = { picked = it; error = ""; step = 2 }, onDismiss = onClose)
        else -> picked?.let { book ->
            AlertDialog(
                onDismissRequest = { if (!busy) onClose() },
                title = { Text(nfcLinkConfirmTitle(book.title), fontWeight = FontWeight.Bold) },
                text = {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (replaces != null) Text(nfcPlaysNowText(replaces), color = palette.muted)
                        NfcPlayOptions(start, { start = it }, loop, { loop = it }, !busy, palette)
                        LanternField(
                            value = name.text,
                            onValueChange = { name.touched = true; name.text = it.take(NFC_CARD_NAME_MAX) },
                            enabled = !busy,
                            label = { Text(NFC_ORIGINAL_CARD_OPTIONAL) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (name.looking && name.text.isBlank()) Text(NFC_ORIGINAL_CARD_LOOKING, color = palette.muted, fontSize = 13.sp)
                        Text(NFC_LINK_FAMILY_NOTE, color = palette.muted)
                        if (error.isNotEmpty()) {
                            Text(error, color = palette.dangerInk, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            busy = true
                            error = ""
                            val typed = name.text.trim()
                            name.saving = true
                            name.savedBlank = typed.isEmpty()
                            val startedFor = api.signedInUserId
                            scope.launch {
                                api.saveNfcLink(cardId, book.slug, start, loop, typed.ifEmpty { if (clearsName) "" else null }).fold(
                                    {
                                        name.saved = true
                                        // A lookup that ended during the save fills a name the parent left blank.
                                        val late = name.found
                                        if (late != null && nfcLateFillAllowed(name.savedBlank, startedFor, api.signedInUserId)) {
                                            lookupScope.launch { api.fillNfcOriginalTitle(cardId, late) }
                                        }
                                        onSaved(it, book)
                                    },
                                    {
                                        name.saving = false
                                        name.savedBlank = false
                                        name.found?.takeIf { name.text.isBlank() && !name.touched }?.let { f -> name.text = f }
                                        name.found = null
                                        error = failText(it, "Couldn't link the card", onSessionExpired)
                                    },
                                )
                                busy = false
                            }
                        },
                    ) { Text(if (busy) "Saving..." else "Link card") }
                },
                dismissButton = {
                    if (presetBook != null) {
                        TextButton(enabled = !busy, onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                    } else {
                        TextButton(enabled = !busy, onClick = { step = 1 }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
                    }
                },
            )
        }
    }
}

/** A searchable list of the library's books, each with its cover and title. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NfcBookPicker(cards: List<LanternCard>, palette: LanternPalette, onPick: (LanternCard) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val shown = remember(cards, query) { filterLibraryCards(cards, "all", null, "all", query, "title") }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.surface,
        contentColor = palette.ink,
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Choose a book", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            LanternField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search books") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Search books" },
            )
            if (shown.isEmpty()) Text(emptyMessage(query), color = palette.muted, modifier = Modifier.padding(vertical = 12.dp))
            LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                items(shown, key = { it.slug }) { card -> NfcBookRow(card, palette, Modifier.clickable(onClickLabel = "Choose ${card.title}") { onPick(card) }) }
            }
        }
    }
}

@Composable
private fun NfcBookRow(card: LanternCard, palette: LanternPalette, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NfcCover(card.displayCoverUrl(), card.title, palette)
        Column(modifier = Modifier.weight(1f)) {
            Text(card.title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (card.author.isNotBlank()) Text(card.author, color = palette.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable
private fun NfcCover(model: String?, title: String, palette: LanternPalette) {
    CoverImage(
        model = model, title = "", palette = palette, contentDescription = null, contentScale = ContentScale.Crop,
        modifier = Modifier.size(width = 40.dp, height = 56.dp).clip(RoundedCornerShape(6.dp)).background(palette.alt),
    )
}

/** How a linked card plays: where it starts (two radio rows) and whether the book repeats (a checkbox row). */
@Composable
private fun NfcPlayOptions(start: NfcStart, onStart: (NfcStart) -> Unit, loop: Boolean, onLoop: (Boolean) -> Unit, enabled: Boolean, palette: LanternPalette) {
    Column {
        Column(Modifier.selectableGroup()) {
            listOf(NfcStart.RESUME to NFC_START_RESUME_LABEL, NfcStart.BEGINNING to NFC_START_BEGINNING_LABEL).forEach { (value, label) ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected = start == value, enabled = enabled, role = Role.RadioButton) { onStart(value) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    RadioButton(selected = start == value, onClick = null, enabled = enabled)
                    Text(label, color = palette.ink)
                }
            }
        }
        LanternCheckRow(loop, onLoop, enabled = enabled) { Text(NFC_LOOP_LABEL, color = palette.ink) }
    }
}

/**
 * Changing or removing one link: its book (with "Choose another book"), how it plays, Save and Remove. Used by the
 * "Linked cards" page and by "Change" after a linked card started. [canChange] is false with no connection: the
 * link is shown but nothing can be saved or removed. A link whose book is gone cannot be saved until another is chosen.
 */
@Composable
fun NfcLinkEditor(
    link: NfcLink,
    cards: List<LanternCard>,
    palette: LanternPalette,
    api: LanternApi,
    canChange: Boolean,
    onChanged: (NfcLinks, String) -> Unit,
    onClose: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var book by remember { mutableStateOf(link.slug?.let { s -> cards.firstOrNull { it.slug == s } }) }
    var start by remember { mutableStateOf(link.start) }
    var loop by remember { mutableStateOf(link.loop) }
    var original by remember { mutableStateOf(link.originalTitle.orEmpty()) }
    var choosing by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // One flag for the whole editor, so choosing a book or confirming a removal never lets a tap play a card.
    DisposableEffect(Unit) {
        NfcTaps.linking = true
        onDispose { NfcTaps.linking = false }
    }
    val bookTitle = book?.title ?: link.title
    when {
        choosing -> NfcBookPicker(cards, palette, onPick = { book = it; error = ""; choosing = false }, onDismiss = { choosing = false })
        confirmRemove -> AlertDialog(
            onDismissRequest = { if (!busy) confirmRemove = false },
            title = { Text("Remove this link?", fontWeight = FontWeight.Bold) },
            text = { Text(nfcRemoveText(link, bookTitle)) },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        busy = true
                        scope.launch {
                            api.removeNfcLink(link.cardId).fold(
                                { onChanged(it, "Link removed") },
                                { confirmRemove = false; error = failText(it, "Couldn't remove the link", onSessionExpired) },
                            )
                            busy = false
                        }
                    },
                ) { Text("Remove", color = palette.dangerInk) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmRemove = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
        )
        else -> AlertDialog(
            onDismissRequest = { if (!busy) onClose() },
            title = { Text("Linked card", fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        NfcCover(book?.displayCoverUrl(), bookTitle.orEmpty(), palette)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(bookTitle ?: NFC_LINK_GONE_TITLE, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("Card ${link.cardId}", color = palette.muted, fontSize = 12.sp)
                        }
                    }
                    TextButton(enabled = canChange && !busy, onClick = { choosing = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Choose another book") }
                    NfcPlayOptions(start, { start = it }, loop, { loop = it }, canChange && !busy, palette)
                    LanternField(
                        value = original,
                        onValueChange = { original = it.take(NFC_CARD_NAME_MAX) },
                        enabled = canChange && !busy,
                        label = { Text(NFC_ORIGINAL_CARD_LABEL) },
                        supportingText = if (original.isBlank()) ({ Text(NFC_ORIGINAL_CARD_HINT) }) else null,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(NFC_LINK_FAMILY_NOTE, color = palette.muted)
                    if (!canChange) Text(NFC_LINKS_NEEDS_CONNECTION, color = palette.muted, fontSize = 13.sp)
                    if (error.isNotEmpty()) {
                        Text(error, color = palette.dangerInk, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                }
            },
            // Up to three buttons are stacked, so large text never squeezes them side by side.
            confirmButton = {
                Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                    TextButton(
                        enabled = canChange && !busy && book != null,
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            val chosen = book ?: return@TextButton
                            busy = true
                            error = ""
                            scope.launch {
                                api.saveNfcLink(link.cardId, chosen.slug, start, loop, nfcOriginalTitleChange(link.originalTitle, original)).fold(
                                    { onChanged(it, nfcLinkSavedText(chosen.title)) },
                                    { error = failText(it, "Couldn't save the link", onSessionExpired) },
                                )
                                busy = false
                            }
                        },
                    ) { Text(if (busy) "Saving..." else "Save") }
                    TextButton(enabled = canChange && !busy, onClick = { confirmRemove = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Remove", color = palette.dangerInk)
                    }
                    TextButton(enabled = !busy, onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            },
        )
    }
}

/** The "Linked cards" row of Settings: whether it shows, and how many links there are once known. */
class NfcLinksCount(val show: Boolean, val count: Int?)

/** Counts the family's links for Settings, again after each save. Not shown when the server doesn't have the feature. */
@Composable
fun rememberNfcLinksCount(api: LanternApi, allowed: Boolean): NfcLinksCount {
    var count by remember { mutableStateOf<Int?>(null) }
    var unsupported by remember { mutableStateOf(false) }
    val saves by api.nfcSaves.collectAsState()
    LaunchedEffect(saves, allowed) {
        if (!allowed) return@LaunchedEffect
        when (val r = api.nfcLinks()) {
            is LanternApi.NfcLinksResult.Got -> count = r.links.links.size
            LanternApi.NfcLinksResult.Unsupported -> unsupported = true
            is LanternApi.NfcLinksResult.Failed -> {}
        }
    }
    return NfcLinksCount(allowed && !unsupported, count)
}

/**
 * The "Linked cards" page (parents), opened from Settings: the family's switch for relinking and the card-opening
 * help first, so they stay in reach, then every link sorted by book title. A search field comes with a long list.
 * A tap on a link opens [NfcLinkEditor]. With no connection the saved copy shows and nothing can change.
 */
@Composable
fun NfcLinksPage(api: LanternApi, cards: List<LanternCard>, palette: LanternPalette, onBack: () -> Unit, onSessionExpired: () -> Unit) {
    val context = LocalContext.current
    var reload by remember { mutableIntStateOf(0) }
    var info by remember { mutableStateOf<NfcLinks?>(null) }
    var stale by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<NfcLink?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val saves by api.nfcSaves.collectAsState()
    BackHandler(onBack = onBack)
    LaunchedEffect(reload, saves) {
        failed = ""
        when (val r = api.nfcLinks()) {
            is LanternApi.NfcLinksResult.Got -> { info = r.links; stale = r.stale }
            LanternApi.NfcLinksResult.Unsupported -> onBack()
            is LanternApi.NfcLinksResult.Failed -> failed = failText(r.error, "Couldn't load linked cards", onSessionExpired)
        }
    }
    val current = info
    val canChange = !stale && !ConnectionState.offline
    val shown = remember(current, cards, query) { current?.let { nfcLinksShown(it.links, cards, if (nfcLinksSearchable(it.links.size)) query else "") }.orEmpty() }
    fun apply(result: Result<NfcLinks>) {
        result.fold({ info = it }, { status = failText(it, "That didn't work", onSessionExpired) })
        busy = false
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "back") { TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to Settings") } }
        item(key = "title") {
            Text(NFC_LINKS_TITLE, color = palette.ink, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.semantics { heading() })
        }
        if (current != null) item(key = "relink") {
            SettingCard(
                NFC_RELINK_TITLE, NFC_RELINK_DETAIL, palette,
                onClick = if (busy || !canChange) null else ({ busy = true; scope.launch { apply(api.setNfcRelink(!current.allowRelink)) } }),
                role = Role.Switch,
            ) {
                LanternSwitch(checked = current.allowRelink, onCheckedChange = null, enabled = !busy && canChange)
            }
        }
        if (showCardOpeningSetting(parent = true, hasNfc = nfcAdapter(context) != null, sdk = android.os.Build.VERSION.SDK_INT)) {
            item(key = "open_closed") { CardOpeningSetting(palette) }
        }
        if (current != null && !canChange) item(key = "offline") { Text(NFC_LINKS_NEEDS_CONNECTION, color = palette.muted, fontSize = 13.sp) }
        if (current != null && nfcLinksSearchable(current.links.size)) item(key = "search") {
            LanternField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search linked cards") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search linked cards" },
            )
        }
        if (status.isNotEmpty()) item(key = "status") {
            Text(status, color = palette.muted, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        when {
            current == null -> if (failed.isNotEmpty()) item(key = "failed") {
                Column {
                    Text(failed, color = palette.dangerInk, fontSize = 13.sp)
                    TextButton(onClick = { reload++ }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Try again") }
                }
            }
            current.links.isEmpty() -> item(key = "empty") { Text(NFC_LINK_EMPTY, color = palette.muted, fontSize = 14.sp) }
            shown.isEmpty() -> item(key = "no_match") { Text(NFC_LINKS_NO_MATCH, color = palette.muted, fontSize = 14.sp) }
            else -> {
                val bySlug = cards.associateBy { it.slug }
                items(shown, key = { "link_${it.cardId}" }) { link ->
                    val book = link.slug?.let { bySlug[it] }
                    NfcLinkRow(link, book, nfcLinkUnused(link, current.allowRelink, cards), palette) { editing = link }
                }
            }
        }
    }
    editing?.let { link ->
        NfcLinkEditor(
            link = link, cards = cards, palette = palette, api = api, canChange = canChange,
            onChanged = { links, done -> info = links; status = done; editing = null },
            onClose = { editing = null },
            onSessionExpired = onSessionExpired,
        )
    }
}

/** One linked card in the list: the book's cover and title, the original card's name when known, the card's ID, how it plays, and a note when it does nothing. */
@Composable
private fun NfcLinkRow(link: NfcLink, book: LanternCard?, unused: Boolean, palette: LanternPalette, onClick: () -> Unit) {
    val title = book?.title ?: link.title ?: NFC_LINK_GONE_TITLE
    val summary = nfcLinkSummary(link)
    Card(
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.alt),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Change card ${link.cardId}", onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(16.dp).heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NfcCover(book?.displayCoverUrl(), title, palette)
            Column(modifier = Modifier.weight(1f)) {
                Text(title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                link.originalTitle?.let { Text(nfcOriginalCardLine(it), color = palette.muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                Text("Card ${link.cardId}", color = palette.muted, fontSize = 12.sp)
                if (summary.isNotEmpty()) Text(summary, color = palette.muted, fontSize = 12.sp)
                if (unused) Text(NFC_LINK_UNUSED, color = palette.muted, fontSize = 12.sp)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
        }
    }
}
