package app.lantern.player

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material.icons.filled.LibraryAddCheck
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Nfc
import androidx.compose.material.icons.outlined.Output
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Opens the card maker on a draft; provided to someone who may add cards, else null. */
val LocalReviewDraft = staticCompositionLocalOf<((DraftStart) -> Unit)?> { null }

/**
 * Cover, description and details of one card in a modal bottom sheet, with Play and Up Next
 * (the web `CardInfo` dialog). Card ID and Version are shown to parents only.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CardDetailsSheet(
    listed: LanternCard,
    palette: LanternPalette,
    parent: Boolean,
    onPlay: () -> Unit,
    onToggleUpNext: () -> Unit,
    onDismiss: () -> Unit,
    /** Server admin outside the parent lock: shows Edit details (and Export for Audiobookshelf cards). */
    api: LanternApi? = null,
    canEdit: Boolean = false,
    onSessionExpired: () -> Unit = {},
    /** The card as it is after an edit, for the library to show. */
    onEdited: (LanternCard) -> Unit = {},
    /** False when opened from the admin lists, where there is no player: hides Play and Up Next. */
    canPlay: Boolean = true,
    /** The button for a child's curated shelf; null for none. */
    shelfLabel: String? = null,
    onShelf: Boolean = false,
    onShelfClick: () -> Unit = {},
) {
    // The card as read again after a podcast refresh; the caller's copy may be the old one.
    var reread by remember(listed.slug) { mutableStateOf<LanternCard?>(null) }
    val card = reread ?: listed
    var editing by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var viewingCover by remember { mutableStateOf(false) }
    var writingNfc by remember { mutableStateOf(false) }
    // Where a finished copy is opened; null for anyone who may not add cards.
    val reviewDraft = LocalReviewDraft.current
    var copying by remember(listed.slug) { mutableStateOf(false) }
    var copyJob by remember(listed.slug) { mutableStateOf<ImportJob?>(null) }
    var copyProblem by remember(listed.slug) { mutableStateOf("") }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Linking a card is for adults on a phone that has NFC.
    val canLinkNfc = showNfcLinkButton(parent, remember { nfcAdapter(context) != null })
    var savingArchive by remember { mutableStateOf(false) }
    // Asking which file to download, for a card with edits.
    var choosingDownload by remember { mutableStateOf(false) }
    var archiveMessage by remember { mutableStateOf("") }
    var savingCover by remember { mutableStateOf(false) }
    var coverMessage by remember { mutableStateOf("") }
    // The original .7z, saved where the person chooses (parents only, like the web "Download .7z").
    val archiveSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-7z-compressed")) { dest ->
        if (dest == null || api == null) return@rememberLauncherForActivityResult
        scope.launch {
            savingArchive = true; archiveMessage = ""
            api.downloadArchive(context, card.downloadUrl, dest)
                .onSuccess { archiveMessage = "Saved." }
                .onFailure { archiveMessage = failText(it, "The download failed", onSessionExpired) }
            savingArchive = false
        }
    }
    val coverSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { dest ->
        val url = card.coverUrl
        if (dest == null || url.isNullOrBlank()) return@rememberLauncherForActivityResult
        scope.launch {
            savingCover = true; coverMessage = ""
            val result = if (url.startsWith("file://")) {
                runCatching {
                    val src = java.io.File(java.net.URI(url))
                    val out = context.contentResolver.openOutputStream(dest) ?: error("Couldn't write the file.")
                    src.inputStream().use { input -> out.use { input.copyTo(it) } }
                }
            } else if (api != null) {
                api.downloadFile(context, url, dest)
            } else {
                Result.failure(IllegalStateException("Not connected"))
            }
            result
                .onSuccess { coverMessage = "Saved." }
                .onFailure { coverMessage = failText(it, "The download failed", onSessionExpired) }
            savingCover = false
        }
    }
    fun close(after: () -> Unit = {}) {
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            after()
        }
    }
    fun duplicate() {
        if (api == null || copying) return
        copying = true; copyProblem = ""; copyJob = null
        scope.launch {
            api.duplicateCard(card.slug).fold(
                // Asked about here until it ends; closing the sheet leaves it running, listed on the Cards page.
                onSuccess = { id ->
                    var missed = 0
                    while (copying) {
                        val asked = api.fetchAbsJob(id)
                        val job = asked.getOrNull()
                        if (job == null) {
                            val failure = asked.exceptionOrNull()
                            if (failure is SessionExpired) { onSessionExpired(); copying = false }
                            else if (++missed >= 15) { copying = false; copyProblem = "Couldn't check on the copy. Look for it on the Cards page." }
                        } else {
                            missed = 0
                            copyJob = job
                            if (!isRunning(job)) {
                                copying = false
                                val draft = sourceDraft(job)
                                if (draft != null && reviewDraft != null) close { reviewDraft(draft) }
                                else copyProblem = jobStatusText(job)
                            }
                        }
                        if (copying) delay(1000)
                    }
                },
                onFailure = { copyProblem = failText(it, "Couldn't copy the card", onSessionExpired); copying = false },
            )
        }
    }
    val added = card.addedAt.takeIf { it > 0 }?.let { DateFormat.getDateInstance().format(Date((it * 1000).toLong())) }
    val rows = infoRows(card, parent, added)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.surface,
        contentColor = palette.ink,
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                CoverImage(
                    model = card.displayCoverUrl(),
                    title = card.title,
                    palette = palette,
                    contentDescription = if (card.coverUrl != null) "View full-size cover" else null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .width(96.dp)
                        .height(152.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.alt)
                        .let { m -> if (card.coverUrl != null) m.clickable { viewingCover = true } else m },
                )
                Text(
                    card.title,
                    color = palette.ink,
                    fontSize = 22.sp,
                    fontFamily = HeadingFont,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.weight(1f).align(Alignment.CenterVertically),
                )
                // Moved by the button's own inset, so the X lines up with the edge of what is below it.
                IconButton(onClick = { close() }, modifier = Modifier.offset(x = 12.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = palette.muted)
                }
            }
            Text(
                card.description.trim().ifEmpty { "No description." },
                color = palette.muted,
                fontSize = 14.sp,
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                rows.forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(palette.alt).padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(row.label, color = palette.muted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(12.dp))
                        Text(row.value, color = palette.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            // Listening first: Play, then what puts the book somewhere. These close the sheet so the message can be seen.
            if (canPlay || shelfLabel != null) {
                Column(modifier = Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canPlay) {
                        Button(onClick = { close(onPlay) }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(22.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (card.isInProgress()) "Resume" else "Play", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        }
                    }
                    // Hidden when this person may not download the book (a child's offline rule).
                    val download = if (canPlay) downloadQuickAction(card) else null
                    QuickActions(
                        listOfNotNull(
                            if (!canPlay) null else QuickAction(
                                upNextLabel(card),
                                if (card.inUpNext) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                                on = card.inUpNext,
                            ) { close(onToggleUpNext) },
                            shelfLabel?.let {
                                QuickAction(it, if (onShelf) Icons.Default.LibraryAddCheck else Icons.Default.LibraryAdd, on = onShelf) { close(onShelfClick) }
                            },
                            download,
                        ),
                        palette,
                    )
                }
            }
            val refreshRows = podcastRefreshRows(
                api, canEdit, card.slug, palette,
                onRefreshed = {
                    scope.launch {
                        api?.fetchLibrary()?.getOrNull()?.firstOrNull { it.slug == listed.slug }?.let { reread = it; onEdited(it) }
                    }
                },
                onSessionExpired = onSessionExpired,
            )
            // Looking after the card: everything else, one line each.
            val rowsBelow = buildList<@Composable ColumnScope.() -> Unit> {
                if (canEdit && api != null) add {
                    ActionRow("Edit details", Icons.Outlined.Edit, palette) { editing = true }
                }
                if (reviewDraft != null && api != null) add {
                    ActionRow(
                        "Duplicate card", Icons.Outlined.ContentCopy, palette,
                        hint = when {
                            copying -> copyProgressText(copyJob)
                            copyProblem.isNotEmpty() -> copyProblem
                            else -> "A new card you can change. This one stays as it is."
                        },
                        hintIsError = !copying && copyProblem.isNotEmpty(),
                        enabled = !copying,
                    ) { duplicate() }
                    val running = copyJob?.takeIf { copying }
                    if (running != null) TextButton(
                        onClick = {
                            scope.launch {
                                api.cancelAbsJob(running.id).onFailure { copyProblem = failText(it, "Couldn't stop it", onSessionExpired) }
                            }
                        },
                        modifier = Modifier.padding(start = ACTION_ROW_TEXT_START - 12.dp).heightIn(min = 48.dp),
                    ) { Text("Cancel", color = palette.accentInk) }
                }
                if (canLinkNfc) add {
                    ActionRow(NFC_LINK_BUTTON_LABEL, Icons.Outlined.Nfc, palette, hint = NFC_LINK_BUTTON_HELP) { writingNfc = true }
                }
                if (!card.coverUrl.isNullOrBlank()) add {
                    val canSave = parent && (api != null || card.coverUrl.startsWith("file://"))
                    ActionRow(if (canSave) "View or download cover" else "View full cover", Icons.Outlined.Image, palette) { viewingCover = true }
                }
                if (parent && api != null && card.downloadUrl.isNotBlank()) add {
                    ActionRow(
                        "Download .7z",
                        Icons.Outlined.FolderZip,
                        palette,
                        hint = if (savingArchive) "Saving…" else archiveMessage,
                        enabled = !savingArchive,
                    ) {
                        archiveMessage = ""
                        if (card.hasEdits) choosingDownload = true else archiveSaver.launch(card.archiveName.ifBlank { "card.7z" })
                    }
                }
                if (canEdit && api != null && card.isAbs()) add {
                    ActionRow("Export as card file", Icons.Outlined.Output, palette) { exporting = true }
                }
                addAll(refreshRows)
                if (canEdit && api != null) add { ShareWithRow(api, palette, ShareKind.CARD, card.slug, onSessionExpired) }
            }
            Column(modifier = Modifier.padding(top = 8.dp)) { ActionGroup(palette, rowsBelow) }
        }
    }
    if (editing && canEdit && api != null) {
        CardEditor(
            card, api, palette, onSessionExpired,
            onDuplicate = if (reviewDraft == null) null else ({ duplicate() }),
        ) { edited ->
            editing = false
            // Kept here too: not every caller passes the edited card back in.
            if (edited != null) { reread = edited; onEdited(edited) }
        }
    }
    LaunchedEffect(canLinkNfc) { if (!canLinkNfc) writingNfc = false }
    if (writingNfc && canLinkNfc) {
        NfcLinkCardDialog(card, api, palette, onDismiss = { writingNfc = false }, onSessionExpired = onSessionExpired)
    }
    if (exporting && canEdit && api != null) {
        ExportDialog(card.slug, api, palette, onSessionExpired) { exporting = false }
    }
    if (choosingDownload && parent && api != null) {
        EditedDownloadDialog(
            card.slug, api, palette, onSessionExpired,
            onOriginal = { choosingDownload = false; archiveSaver.launch(card.archiveName.ifBlank { "card.7z" }) },
        ) { choosingDownload = false }
    }
    if (viewingCover && !card.coverUrl.isNullOrBlank()) {
        Dialog(onDismissRequest = { viewingCover = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                color = palette.surface,
                contentColor = palette.ink,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            card.title,
                            color = palette.ink,
                            fontFamily = HeadingFont,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 18.sp,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { viewingCover = false }) {
                            Icon(Icons.Default.Close, contentDescription = "Close")
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(440.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(palette.alt),
                        contentAlignment = Alignment.Center,
                    ) {
                        AsyncImage(
                            model = card.coverUrl,
                            contentDescription = "Full-resolution cover for ${card.title}",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (parent && (api != null || card.coverUrl.startsWith("file://"))) {
                            Button(
                                enabled = !savingCover,
                                onClick = { coverMessage = ""; coverSaver.launch(card.coverFileName()) },
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text(if (savingCover) "Saving…" else "Download full photo", fontWeight = FontWeight.Bold)
                            }
                        }
                        TextButton(onClick = { viewingCover = false }) { Text("Close") }
                        if (coverMessage.isNotEmpty()) Text(coverMessage, color = palette.muted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}
