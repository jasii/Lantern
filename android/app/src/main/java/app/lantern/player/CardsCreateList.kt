package app.lantern.player

import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.semantics.role
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.material.icons.outlined.Image
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.Sell
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

/** The card itself: cover, title and author, two rows of settings, the tracks, and Make card. */
@Composable
internal fun CardMainPage(
    api: LanternApi,
    state: CardDraftState,
    palette: LanternPalette,
    listState: LazyListState,
    approvalNote: String?,
    serverAdmin: Boolean,
    cover: DraftCover,
    coverVersion: Int,
    uploads: List<UploadItem>,
    notice: String,
    draftLimit: String,
    loading: Boolean,
    loadFailed: Boolean,
    onLoadAgain: () -> Unit,
    plan: DraftPlan?,
    naming: NamingRun?,
    namingEnds: Map<String, NamingNote>,
    onName: (FileTracks) -> Unit,
    onStopNaming: () -> Unit,
    onSessionExpired: () -> Unit,
    problem: String,
    blocker: String,
    starting: Boolean,
    separating: Boolean,
    onAdd: () -> Unit,
    onRetry: (UploadItem) -> Unit,
    onDismiss: (UploadItem) -> Unit,
    onSeparate: () -> Unit,
    onMake: () -> Unit,
    onBack: () -> Unit,
    onSeeUnfinished: () -> Unit,
) {
    val tracks = state.tracks
    val form = state.form
    var soundOpen by rememberSaveable { mutableStateOf(false) }
    var confirmSeparate by remember { mutableStateOf(false) }
    val chapters = anyChapters(tracks)
    val splitAll = state.split && chapters
    val files = remember(tracks, splitAll, plan) { fileTracks(tracks, splitAll, plan?.tracks) }
    val namingAi = LocalAiTools.current.of(AiFeature.NAMING)
    // Not set up yet: the button still shows, grayed out, with the way to set it up.
    val canName = serverAdmin && plan != null && (plan.canName || namingAi.off)
    // The piece whose icon is being chosen.
    var picking by remember { mutableStateOf<Pair<String, PieceKey>?>(null) }
    val cards = remember(files, state.order) { cardTracks(files, state.order.takeIf { needsPlan(tracks, state.split) }) }
    // While something is dragged: what stays one row.
    var drag by remember { mutableStateOf<DragShape?>(null) }
    fun rowsFor(list: List<CardTrack>, shape: DragShape?) = cardRows(list, state.expanded, shape, canName, naming, namingEnds, splitAll)
    val rows = rowsFor(cards, drag)
    val reorder = rememberDragReorder(listState)
    reorder.ids = movable(rows).map { it.key }
    reorder.onMove = { from, to -> state.arranged(movedTracks(rows, from, to)) }
    reorder.onStart = { key ->
        val shape = dragShape(cards, state.expanded, key)
        drag = shape
        rowsFor(cards, shape).indexOfFirst { it.key == key } - rows.indexOfFirst { it.key == key }
    }
    reorder.onEnd = { key ->
        drag = null
        val now = fileTracks(state.tracks, splitAll, plan?.tracks)
        val after = rowsFor(cardTracks(now, state.order.takeIf { needsPlan(state.tracks, state.split) }), null)
        // Dropped into a closed run, its header stands for it.
        val dropped = rows.firstOrNull { it.key == key }?.tracks?.firstOrNull()?.id
        val at = after.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: after.indexOfFirst { r -> r.tracks.any { it.id == dropped } }
        val was = rows.indexOfFirst { it.key == key }
        if (at < 0 || was < 0) 0 else at - was
    }
    fun moveActions(key: String): List<CustomAccessibilityAction> = listOfNotNull(
        movedBy(cards, state.expanded, key, -1)?.let { moved -> CustomAccessibilityAction("Move up") { state.arranged(moved); true } },
        movedBy(cards, state.expanded, key, 1)?.let { moved -> CustomAccessibilityAction("Move down") { state.arranged(moved); true } },
    )
    // Wide enough for the card's longest number at any font size, so the fields line up.
    val digits = files.sumOf { it.count }.toString().length
    val numberWidth = with(LocalDensity.current) { (digits * 9 + 1).sp.toDp() }

    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
            item(key = "new-head") {
                Column(modifier = Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to Cards", color = palette.accentInk) }
                    PageTitle("New card", palette)
                    if (approvalNote != null) Text(approvalNote, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        val shape = RoundedCornerShape(10.dp)
                        Box(
                            modifier = Modifier.width(84.dp).height(132.dp).clip(shape).background(palette.alt).border(1.dp, palette.border, shape)
                                .clickable(onClickLabel = "Change the cover", role = Role.Button) { state.sub = "cover" },
                        ) {
                            // The strip grows with the font setting; the title stays clear of it.
                            var strip by remember { mutableIntStateOf(0) }
                            CoverArt(api, state.draftId, cover, state.coverChoice, coverVersion, form.title, palette, bottom = with(LocalDensity.current) { strip.toDp() })
                            Box(
                                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { strip = it.height }
                                    .background(palette.surface).padding(vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) { Text("Change", color = palette.accentInk, fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditField(form.title, { state.titleTouched = true; state.form = state.form.copy(title = it.take(CARD_TITLE_MAX)) }, "Title (required)", palette)
                            EditField(form.author, { state.form = state.form.copy(author = it.take(CARD_AUTHOR_MAX)) }, "Author", palette)
                        }
                    }
                }
            }
            item(key = "new-settings") {
                ActionGroup(palette, listOf(
                    { ActionRow("Details", Icons.Outlined.Sell, palette, hint = detailsHint(form), trailing = { RowChevron(palette) }) { state.sub = "details" } },
                    {
                        ActionRow(
                            "Sound and splitting", Icons.Outlined.GraphicEq, palette, hint = soundHint(state.normalise, splitAll, state.tracks.count { it.split == true }),
                            modifier = Modifier.semantics { stateDescription = if (soundOpen) "Expanded" else "Collapsed" },
                            trailing = { Icon(if (soundOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, contentDescription = null, tint = palette.muted) },
                        ) { soundOpen = !soundOpen }
                        if (soundOpen) Column(Modifier.padding(start = ACTION_ROW_TEXT_START, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            LanternToggleRow(
                                "Even out loudness", state.normalise, { state.normalise = it },
                                hint = "Makes quiet and loud tracks closer in volume. Long audio can take several minutes per track.",
                            )
                            if (chapters) LanternToggleRow(
                                "Split by chapters", state.split,
                                // The switch speaks for every file again, whatever was chosen on a track's own page.
                                { on -> state.split = on; state.tracks = state.tracks.map { if (it.splitMarks) it else it.copy(split = null) } },
                                hint = if (state.split) "A file with chapters becomes one track per chapter, and long tracks are cut into parts. Icons then follow each track's place."
                                else "Keep each file as one track.",
                            )
                            if (state.podcast) {
                                val can = canFollowPodcast(tracks, state.split)
                                LanternToggleRow(
                                    "Refresh this card later", state.follow && can, { state.follow = it }, enabled = can,
                                    hint = if (can) "Lets you swap in the newest episodes. Same card, same tag." else "Only whole episodes can be refreshed.",
                                )
                                if (can && state.follow) LanternToggleRow(AUTO_UPDATE_TITLE, state.autoUpdate, { state.autoUpdate = it }, hint = AUTO_UPDATE_HINT)
                            }
                        }
                    },
                    {
                        ActionRow(
                            PICTURES_TITLE, Icons.Outlined.Image, palette,
                            hint = if (state.matchProblem) "Couldn't look for pictures." else picturesHint(tracks, splitAll, state.autoIcons, state.matched, state.matches, plan?.tracks),
                            hintIsError = state.matchProblem,
                            modifier = Modifier.semantics { role = Role.Switch; toggleableState = ToggleableState(state.autoIcons) },
                            trailing = { LanternSwitch(checked = state.autoIcons, onCheckedChange = null) },
                        ) { state.autoIcons = !state.autoIcons }
                        if (state.matchProblem) TextButton(
                            onClick = { state.matchAgain++ },
                            modifier = Modifier.padding(start = ACTION_ROW_TEXT_START - 12.dp).heightIn(min = 48.dp),
                        ) { Text("Try again", color = palette.accentInk) }
                    },
                ))
            }
            item(key = "new-tracks-head") {
                Row(modifier = Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    GroupHeading("Tracks", palette, Modifier.weight(1f))
                    if (tracks.isNotEmpty() || uploads.isNotEmpty()) {
                        TextButton(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) { Text("Add audio", color = palette.accentInk, fontWeight = FontWeight.Bold) }
                    }
                }
            }
            if (loading && tracks.isEmpty()) item(key = "new-loading") { Text("Opening the audio…", color = palette.muted, fontSize = 14.sp) }
            if (loadFailed) item(key = "new-load-failed") { AbsTonalButton("Try again", palette, modifier = Modifier.heightIn(min = 48.dp), onClick = onLoadAgain) }
            if (notice.isNotEmpty()) item(key = "new-notice") { Text(notice, color = palette.muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp)) }
            if (draftLimit.isNotEmpty()) item(key = "new-limit") {
                Column(modifier = Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ErrorText(draftLimit, palette)
                    AbsTonalButton("See unfinished cards", palette, modifier = Modifier.heightIn(min = 48.dp), onClick = onSeeUnfinished)
                }
            }
            itemsIndexed(uploads, key = { _, u -> "upload-${u.key}" }) { i, u ->
                Box(Modifier.groupSlice(first = i == 0, last = i == uploads.lastIndex, palette)) {
                    UploadRow(u, palette, onRetry = { onRetry(u) }, onDismiss = { onDismiss(u) })
                }
            }
            if (uploads.isNotEmpty() && tracks.isNotEmpty()) item(key = "new-gap") { Spacer(Modifier.height(12.dp)) }
            if (tracks.isEmpty() && uploads.isEmpty() && !loading && !loadFailed) item(key = "new-empty") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EmptyNote("No audio on this card yet.", palette)
                    AbsButton("Add audio", palette, modifier = Modifier.heightIn(min = 48.dp), onClick = onAdd)
                }
            }
            itemsIndexed(rows, key = { _, r -> r.key }) { n, r ->
                val slice = reorder.row(r.key).groupSlice(first = n == 0, last = n == rows.lastIndex, palette)
                when (r) {
                    is CardRow.File -> {
                        val file = r.track.file
                        val t = file.track
                        FileRow(
                            name = fileName(t), line = trackLine(t, splitAll, file.planned.size.takeIf { it > 0 }),
                            actions = { moveActions(r.key) }, onOpen = { state.sub = "track:${t.id}" }, palette = palette, modifier = slice,
                            handle = reorder.handle(r.key),
                        ) {
                            val icon = shownIconNum(t, r.track.number)
                            val picture = shownPicture(t, splitAll, state.autoIcons, state.matches, file.planned.singleOrNull())
                            TrackIconChip(icon, picture, palette, Modifier.semantics { contentDescription = if (picture != null) "Picture icon" else "Icon $icon" })
                        }
                    }
                    is CardRow.Run -> {
                        val t = r.file.track
                        FileRow(
                            name = fileName(t), line = runText(r.tracks.size, r.file.count),
                            actions = { moveActions(r.key) }, onOpen = { state.sub = "track:${t.id}" }, palette = palette, modifier = slice,
                            handle = reorder.handle(r.key),
                            extra = {
                                val open = r.open
                                IconButton(
                                    onClick = { state.expanded = state.expanded + (t.id to !open) },
                                    modifier = Modifier.size(48.dp).semantics { stateDescription = if (open) "Expanded" else "Collapsed" },
                                ) {
                                    Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, contentDescription = showPiecesText(r.tracks.size, open), tint = palette.muted)
                                }
                            },
                        ) {
                            Box(Modifier.size(40.dp).iconTile(palette), contentAlignment = Alignment.Center) {
                                Icon(Icons.Outlined.ContentCut, contentDescription = null, tint = IconTileInk, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                    is CardRow.Naming -> Box(slice) {
                        val run = naming?.takeIf { it.trackId == r.file.track.id }
                        val number = cards.firstOrNull { it.trackId == run?.trackId && pieceKey(it.piece) == run.piece }?.number ?: 0
                        NamingRow(r, run, number, busy = naming != null, palette, namingAi, onName = { onName(r.file) }, onStop = onStopNaming)
                    }
                    is CardRow.Piece -> Box(slice) {
                        val card = r.track
                        val t = card.file.track
                        val key = pieceKey(card.piece)
                        val edit = t.pieces[key]
                        PieceRow(
                            piece = card.piece, number = card.number, numberWidth = numberWidth, own = edit?.title.orEmpty(),
                            from = if (r.alone) fileName(t) else "",
                            iconNum = edit?.iconNum ?: defaultIconNum(card.number),
                            picture = piecePicture(edit, card.piece, state.autoIcons), palette = palette,
                            onTitle = { v -> state.change(t.id) { withPiece(it, key) { e -> e.copy(title = v) } } },
                            onIcon = { picking = t.id to key },
                            actions = { moveActions(r.key) }, handle = reorder.handle(r.key),
                        )
                    }
                }
            }
            if (serverAdmin && looksLikeSeparateBooks(tracks, state.removed.isNotEmpty(), uploads.isNotEmpty())) item(key = "new-separate") {
                Box(Modifier.padding(top = 12.dp)) {
                    ActionGroup(palette, listOf {
                        ActionRow(
                            "These look like separate books", Icons.Outlined.LibraryBooks, palette,
                            hint = if (separating) "Splitting…" else "Make a card for each", enabled = !separating,
                        ) { confirmSeparate = true }
                    })
                }
            }
        }
        MakeBar(tracks, plan?.tracks, makeHint(form.title, tracks.size), blocker, problem, starting || separating, palette, onMake = onMake)
    }

    picking?.let { (id, key) ->
        val card = cards.firstOrNull { it.trackId == id && it.file.grouped && pieceKey(it.piece) == key } ?: return@let
        val piece = card.piece
        val edit = card.file.track.pieces[key]
        fun change(how: (PieceEdit) -> PieceEdit) = state.change(id) { withPiece(it, key, how) }
        TrackIconPicker(
            api, palette, trackTitle = pieceName(card.file.track, piece), position = card.number, iconNum = edit?.iconNum, iconId = edit?.iconId,
            auto = state.autoIcons,
            onPicture = { icon -> change { pieceWithPicture(it, icon) } },
            onNumber = { n -> change { pieceWithNumber(it, n) } },
            onSessionExpired = onSessionExpired,
            onClose = { picking = null },
        )
    }

    if (confirmSeparate) {
        AlertDialog(
            onDismissRequest = { confirmSeparate = false },
            title = { Text("Make a card for each?") },
            text = { Text("Each of the ${tracks.size} files becomes its own unfinished card. What you typed here is not kept.") },
            confirmButton = { TextButton(onClick = { confirmSeparate = false; onSeparate() }) { Text("Make a card for each", color = palette.accentInk) } },
            dismissButton = { TextButton(onClick = { confirmSeparate = false }) { Text("Cancel", color = palette.accentInk) } },
        )
    }
}

/** The name of a page, as a heading. */
@Composable
internal fun PageTitle(title: String, palette: LanternPalette) {
    Text(
        title, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, fontFamily = HeadingFont,
        modifier = Modifier.padding(start = 4.dp).semantics { heading() },
    )
}

/** The cover the card will get, filling its box. */
@Composable
internal fun BoxScope.CoverArt(
    api: LanternApi,
    draftId: String,
    cover: DraftCover,
    choice: CoverChoice,
    version: Int,
    title: String,
    palette: LanternPalette,
    /** Covered at the foot of the box by something else. */
    bottom: Dp = 0.dp,
) {
    val note = @Composable { text: String, color: Color ->
        Text(text, color = color, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(6.dp))
    }
    when {
        choice == CoverChoice.GENERATED || (choice == CoverChoice.AUTO && !cover.available) ->
            BoxWithConstraints(Modifier.matchParentSize().padding(start = 8.dp, top = 8.dp, end = 8.dp, bottom = 8.dp + bottom), contentAlignment = Alignment.Center) {
                // Part of the picture of a cover, so it is sized in dp and does not grow with the font setting.
                val size = with(LocalDensity.current) { 14.dp.toSp() }
                val line = 18.dp
                Text(
                    title.trim().ifEmpty { "Your title" }, color = palette.accentInk, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold,
                    fontSize = size, lineHeight = with(LocalDensity.current) { line.toSp() }, textAlign = TextAlign.Center,
                    maxLines = (maxHeight / line).toInt().coerceIn(1, 5), overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { contentDescription = "The title on a plain colored card" },
                )
            }
        choice == CoverChoice.NONE || draftId.isEmpty() -> note("No cover", palette.muted)
        else -> AsyncImage(
            model = api.draftCoverUrl(draftId, version, choice.wire),
            contentDescription = when {
                choice == CoverChoice.EMBEDDED || (choice == CoverChoice.AUTO && cover.source == "embedded") -> "Cover from the audio"
                choice == CoverChoice.AI -> "Picture made with AI"
                else -> pictureName(cover)
            },
            contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun UploadRow(u: UploadItem, palette: LanternPalette, onRetry: () -> Unit, onDismiss: () -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(u.file.name, color = palette.ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            val hint = when (u.state) {
                UploadState.WAITING -> "Waiting"
                UploadState.PROCESSING -> "Reading the audio…"
                UploadState.FAILED -> ""
                UploadState.SENDING -> if (u.file.size != null) "${sizeText(u.sent)} of ${sizeText(u.file.size)}" else sizeText(u.sent)
            }
            Text(hint, color = palette.muted, fontSize = 12.sp)
            if (u.state != UploadState.FAILED) {
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Cancel ${u.file.name}" }) {
                    Text("Cancel", color = palette.muted)
                }
            }
        }
        if (u.state == UploadState.FAILED) {
            ErrorText(u.problem, palette)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AbsTonalButton("Try again", palette, modifier = Modifier.heightIn(min = 48.dp), onClick = onRetry)
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Dismiss", color = palette.muted) }
            }
        } else {
            val pct = if (u.state == UploadState.PROCESSING) 100 else uploadPercent(u.sent, u.file.size)
            LinearProgressIndicator(
                progress = { pct / 100f }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Uploading ${u.file.name}, $pct percent" },
                color = palette.accentFill, trackColor = palette.alt,
            )
        }
    }
}

// The digits on the dark icon tile, whatever the theme.
internal val IconTileInk = Color(0xFFF4F1FF)

/** The dark tile under a track icon; the thin edge keeps it visible on a dark page. */
internal fun Modifier.iconTile(palette: LanternPalette): Modifier =
    clip(RoundedCornerShape(10.dp)).background(palette.pixelBg).border(1.dp, palette.border, RoundedCornerShape(10.dp))

/** A track's icon: its picture, crisp, or else its number, on the same tile. */
@Composable
internal fun TrackIconChip(num: Int, picture: String?, palette: LanternPalette, modifier: Modifier = Modifier) {
    if (picture == null) NumberChip(num, palette, modifier)
    else Box(modifier.size(40.dp).iconTile(palette), contentAlignment = Alignment.Center) {
        AsyncImage(model = picture, contentDescription = null, filterQuality = FilterQuality.None, modifier = Modifier.size(32.dp))
    }
}

/** A number on a dark tile, as the card shows a number icon. */
@Composable
internal fun NumberChip(num: Int, palette: LanternPalette, modifier: Modifier = Modifier) {
    Box(modifier.size(40.dp).iconTile(palette), contentAlignment = Alignment.Center) {
        Text(num.toString(), color = IconTileInk, fontWeight = FontWeight.ExtraBold, fontSize = if (num > 99) 12.sp else 15.sp)
    }
}

/** The bar at the bottom: how many tracks and how long, and the button. */
@Composable
private fun MakeBar(
    tracks: List<EditTrack>,
    plan: List<PlanTrack>?,
    hint: String,
    blocker: String,
    problem: String,
    starting: Boolean,
    palette: LanternPalette,
    onMake: () -> Unit,
) {
    Surface(color = palette.surface, shadowElevation = 6.dp, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(modifier = Modifier.weight(1f).heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
                    if (tracks.isNotEmpty()) {
                        Text(trackCountText(plan?.size ?: tracks.size), color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        Text(trackTimeText(totalDuration(tracks)), color = palette.muted, fontSize = 13.sp)
                    }
                }
                AbsButton(if (starting) "Starting…" else "Make card", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = blocker.isEmpty() && !starting, onClick = onMake)
            }
            if (problem.isNotEmpty()) ErrorText(problem, palette)
            else if (hint.isNotEmpty()) Text(hint, color = palette.muted, fontSize = 13.sp)
        }
    }
}

private fun fileName(t: EditTrack): String = t.title.ifBlank { t.guess }.ifBlank { t.name }

/** A file's row, or the header over a run of its tracks: a tap opens the file's page. */
@Composable
private fun FileRow(
    name: String,
    line: String,
    actions: () -> List<CustomAccessibilityAction>,
    onOpen: () -> Unit,
    palette: LanternPalette,
    modifier: Modifier,
    handle: Modifier,
    extra: @Composable () -> Unit = {},
    chip: @Composable () -> Unit,
) {
    Row(
        modifier = modifier.clickable(onClickLabel = "Open the track", role = Role.Button, onClick = onOpen)
            .semantics { customActions = actions() }
            .heightIn(min = 56.dp).padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        chip()
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(line, color = palette.muted, fontSize = 13.sp)
        }
        Row {
            extra()
            // Screen readers move tracks with the row's actions instead.
            Box(Modifier.size(48.dp).then(handle), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.DragHandle, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
            }
        }
    }
}

/** One track of a split file, looking like the rows of Edit details. */
@Composable
private fun PieceRow(
    piece: PlanTrack,
    number: Int,
    numberWidth: Dp,
    own: String,
    /** The file's name, when none of its other tracks is beside this one. */
    from: String,
    iconNum: Int,
    picture: String?,
    palette: LanternPalette,
    onTitle: (String) -> Unit,
    onIcon: () -> Unit,
    actions: () -> List<CustomAccessibilityAction>,
    handle: Modifier,
) {
    // What is in the box while it is being typed in; emptied, it shows the guess again once left.
    var typing by remember { mutableStateOf<String?>(null) }
    val name = own.ifBlank { piece.guess }
    Column(Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        TrackTitleRow(
            num = number, numberWidth = numberWidth, value = typing ?: name, onValue = { typing = it; onTitle(it) },
            placeholder = piece.guess, enabled = true, fieldName = "Title of track $number", iconNum = iconNum, iconUrl = picture,
            iconName = "Change the icon for track $number, $name", onIcon = onIcon, palette = palette,
            fieldModifier = Modifier.onFocusChanged { if (!it.isFocused) typing = null },
        ) {
            // Narrower than the file rows' handle, so the name keeps its room.
            Box(
                Modifier.size(width = 32.dp, height = 48.dp).then(handle)
                    .semantics { contentDescription = "Move track $number, $name"; customActions = actions() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.DragHandle, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
            }
        }
        val length = playerClock(((piece.end - piece.start) * 1000).toLong())
        Text(
            if (from.isEmpty()) length else "$length, $from", color = palette.muted, fontSize = 12.sp,
            modifier = Modifier.padding(start = numberWidth + 8.dp),
        )
    }
}

/** Naming a split file's tracks from their audio: the offer, how far it is, and how it ended. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NamingRow(row: CardRow.Naming, run: NamingRun?, number: Int, busy: Boolean, palette: LanternPalette, ai: Ai, onName: () -> Unit, onStop: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (run != null) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                Text(namingText(number, run.step, run.of), color = palette.ink, fontSize = 14.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = onStop, modifier = Modifier.heightIn(min = 48.dp)) { Text("Stop", color = palette.accentInk) }
            }
        } else {
            if (row.offer > 0) {
                AbsTonalButton(nameButtonText(row.offer), palette, modifier = Modifier.heightIn(min = 48.dp), enabled = !busy && !ai.off, onClick = onName)
                if (ai.off) AiSetupLink(ai, palette)
                Text(ai.problem.ifEmpty { NAMING_NOTE }, color = palette.muted, fontSize = 12.sp)
            }
            row.note?.let { Text(it.text, color = if (it.failed) palette.dangerInk else palette.muted, fontSize = 13.sp) }
        }
    }
}

/** Keep, discard or stay, stacked so each has a whole line. */
@Composable
internal fun LeaveChoices(palette: LanternPalette, discarding: Boolean, canKeep: Boolean, onKeep: () -> Unit, onDiscard: () -> Unit, onCancel: () -> Unit) {
    Column(horizontalAlignment = Alignment.End) {
        if (canKeep) TextButton(enabled = !discarding, onClick = onKeep, modifier = Modifier.heightIn(min = 48.dp)) { Text("Keep it for later", color = palette.accentInk) }
        TextButton(enabled = !discarding, onClick = onDiscard, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (discarding) "Removing…" else "Discard", color = palette.dangerInk) }
        TextButton(enabled = !discarding, onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel", color = palette.accentInk) }
    }
}
