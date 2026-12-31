package app.lantern.player

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One track: its name and icon, listening to it, its place, splitting it, and taking it off the card. */
@Composable
internal fun TrackPage(
    api: LanternApi,
    state: CardDraftState,
    track: EditTrack,
    /** All the card's tracks in order. A split file has no place among them of its own. */
    cards: List<CardTrack>,
    isFile: Boolean,
    /** What the card's plan says about this track, when it stays whole and there is a plan. */
    planned: PlanTrack?,
    preview: PreviewPlayer,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onBack: () -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    val own = cards.firstOrNull { it.trackId == track.id }
    val position = own?.number ?: 1
    val splitAll = state.split && anyChapters(state.tracks)
    val name = track.title.ifBlank { track.guess }.ifBlank { track.name }
    val url = api.draftTrackUrl(state.draftId, track.id)
    val icon = shownIconNum(track, position)
    val picture = shownPicture(track, splitAll, state.autoIcons, state.matches, planned)

    val up = own?.let { movedBy(cards, state.expanded, it.id, -1) }
    val down = own?.let { movedBy(cards, state.expanded, it.id, 1) }

    CardPageFrame("the card", if (isFile) name else "Track $position of ${cards.sumOf { it.width }}", palette, onBack) {
        item(key = "track-title") {
            EditField(track.title, { v -> state.change(track.id) { it.copy(title = v.take(CARD_TRACK_TITLE_MAX)) } }, "Title", palette, placeholder = track.guess)
        }
        // A split file isn't a track, so it has no icon of its own.
        if (!isFile) item(key = "track-icon") {
            Box(Modifier.padding(top = 12.dp)) {
                ActionGroup(palette, listOf {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "Change the icon", role = Role.Button) { picking = true }
                            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TrackIconChip(icon, picture, palette)
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Icon", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(iconHint(track, position, picture), color = palette.muted, fontSize = 13.sp)
                        }
                        RowChevron(palette)
                    }
                })
            }
        }
        item(key = "track-listen") {
            val current = preview.key == track.id
            Box(Modifier.padding(top = 12.dp)) {
                ActionGroup(palette, listOf {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconButton(onClick = { preview.toggle(track.id, url) }, modifier = Modifier.size(48.dp)) {
                                if (current && preview.loading) {
                                    CircularProgressIndicator(Modifier.size(22.dp).semantics { contentDescription = "Loading $name" }, strokeWidth = 2.dp, color = palette.accentFill)
                                } else {
                                    val playing = current && preview.playing
                                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = "${if (playing) "Pause" else "Play"} $name", tint = palette.accentInk)
                                }
                            }
                            Text("Listen", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                            Text(playerClock((track.duration * 1000).toLong()), color = palette.muted, fontSize = 12.sp)
                        }
                        if (current) PreviewPosition(preview, name, track.duration, palette)
                    }
                })
            }
        }
        item(key = "track-actions") {
            val rows = buildList<@Composable ColumnScope.() -> Unit> {
                if (!isFile) {
                    add { ActionRow("Move up", Icons.Default.KeyboardArrowUp, palette, enabled = up != null) { up?.let { state.arranged(it) } } }
                    add { ActionRow("Move down", Icons.Default.KeyboardArrowDown, palette, enabled = down != null) { down?.let { state.arranged(it) } } }
                }
                add {
                    ActionRow(
                        "Split this track", Icons.Outlined.ContentCut, palette,
                        hint = if (wouldCut(track, splitAll)) trackLine(track, splitAll, null).takeIf { it.endsWith(" tracks") } ?: "Split"
                        else if (track.hasChapters) countText(track.chapterCount, "chapter") else "Not split",
                        trailing = { RowChevron(palette) },
                    ) { state.sub = "split:${track.id}" }
                }
            }
            Box(Modifier.padding(top = 12.dp)) { ActionGroup(palette, rows) }
        }
        item(key = "track-remove") {
            Box(Modifier.padding(top = 24.dp)) {
                ActionGroup(palette, listOf {
                    ActionRow("Remove from card", Icons.Outlined.Delete, palette, danger = true) {
                        preview.release()
                        onBack()
                        state.removed = state.removed + track.id
                        state.tracks = state.tracks.filter { it.id != track.id }
                    }
                })
            }
        }
    }

    if (picking) {
        TrackIconPicker(
            api, palette, trackTitle = name, position = position, iconNum = track.iconNum, iconId = track.iconId,
            auto = state.autoIcons,
            onPicture = { icon -> state.change(track.id) { withPicture(it, icon) } },
            onNumber = { n -> state.change(track.id) { withNumber(it, n) } },
            onSessionExpired = onSessionExpired,
            onClose = { picking = false },
        )
    }
}

private enum class SplitWay(val label: String) { CHAPTERS("Chapters"), PAUSES("Pauses"), TIMES("Times") }

/** Where to cut a track: at the file's chapters, at its pauses, or at typed times. */
@Composable
internal fun SplitPage(
    api: LanternApi,
    state: CardDraftState,
    track: EditTrack,
    preview: PreviewPlayer,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // The file's own chapters are hidden while a person's marks are on the track; taking those off brings them back.
    val fileChapters = if (!track.splitMarks && track.hasChapters) track.chapterCount else track.fileChapters
    val ways = SplitWay.entries.filter { it != SplitWay.CHAPTERS || fileChapters > 1 }
    var chosen by rememberSaveable { mutableStateOf<SplitWay?>(null) }
    val way = chosen?.takeIf { it in ways } ?: when {
        track.splitMarks -> SplitWay.TIMES
        fileChapters > 1 -> SplitWay.CHAPTERS
        else -> SplitWay.PAUSES
    }
    var amount by rememberSaveable { mutableStateOf(PauseAmount.MEDIUM) }
    var pauses by remember { mutableStateOf<PauseSearch?>(null) }
    var pausesProblem by remember { mutableStateOf("") }
    var again by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    val url = api.draftTrackUrl(state.draftId, track.id)

    LaunchedEffect(way == SplitWay.PAUSES, again) {
        if (way != SplitWay.PAUSES || pauses?.state == "done") return@LaunchedEffect
        pausesProblem = ""
        var start = true
        while (true) {
            val r = api.trackPauses(state.draftId, track.id, start)
            r.fold(
                onSuccess = { pauses = it },
                onFailure = { pausesProblem = failText(it, "Couldn't listen for pauses", onSessionExpired) },
            )
            if (r.getOrNull()?.state != "running") break
            start = false
            delay(1000)
        }
    }

    val text = state.times[track.id] ?: if (track.splitMarks) timesText(track.chapters) else ""
    val typed = remember(text, track.duration) { parseTimes(text, track.duration) }
    val shown = when (way) {
        SplitWay.CHAPTERS -> if (track.splitMarks) emptyList() else track.chapters
        SplitWay.PAUSES -> pauses?.takeIf { it.state == "done" }?.options?.get(amount).orEmpty()
        SplitWay.TIMES -> piecesOfTimes(typed.marks, track.duration)
    }
    val count = if (way == SplitWay.CHAPTERS) fileChapters else shown.size
    val ready = when (way) {
        SplitWay.CHAPTERS -> true
        SplitWay.PAUSES -> shown.size in 2..MARKS_MAX
        // One late time counts too: it makes the "Intro" and the part after it.
        SplitWay.TIMES -> shown.size in 2..MARKS_MAX
    }
    val split = isSplit(track, state.split && anyChapters(state.tracks))

    /** Sends the marks (null to leave them alone), then keeps this track split or whole. */
    fun save(marks: List<TimeMark>?, on: Boolean) {
        busy = true
        problem = ""
        scope.launch {
            val r = if (marks == null) Result.success(null) else api.setTrackMarks(state.draftId, track.id, marks)
            r.fold(
                onSuccess = { reply ->
                    if (reply != null) state.tracks = mergeTracks(state.tracks, reply.tracks, state.removed)
                    state.change(track.id) { it.copy(split = on) }
                    // The box starts from the marks again next time.
                    state.times = state.times - track.id
                    onBack()
                },
                onFailure = { problem = failText(it, "Couldn't save the split", onSessionExpired) },
            )
            busy = false
        }
    }

    CardPageFrame(
        "the track", "Split this track", palette, onBack,
        bottom = {
            ErrorText(problem, palette)
            LanternButton(
                enabled = ready && !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                onClick = {
                    save(
                        when (way) {
                            SplitWay.CHAPTERS -> if (track.splitMarks) emptyList() else null
                            SplitWay.PAUSES -> shown.map { TimeMark(it.title, it.start) }
                            SplitWay.TIMES -> if (typed.marks.size > 1) typed.marks else shown.map { TimeMark(it.title, it.start) }
                        },
                        on = true,
                    )
                },
            ) { Text(if (busy) "Saving…" else useTracksText(if (ready) count else 0), fontWeight = FontWeight.Bold) }
            if (split && (track.splitMarks || track.hasChapters || track.duration > LONG_TRACK_SECONDS)) {
                TextButton(enabled = !busy, onClick = { save(if (track.splitMarks) emptyList() else null, on = false) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Don't split", color = palette.accentInk)
                }
            }
        },
    ) {
        item(key = "split-ways") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 12.dp)) {
                if (ways.size > 1) LanternSegments(ways.map { it to it.label }, way) { chosen = it }
                when (way) {
                    SplitWay.CHAPTERS -> Text("This file has ${countText(fileChapters, "chapter")}.", color = palette.muted, fontSize = 13.sp)
                    SplitWay.PAUSES -> {
                        val search = pauses
                        if (search?.state == "done") {
                            LanternSegments(PauseAmount.entries.map { it to it.label }, amount) { amount = it }
                            if (shown.isEmpty()) Text("No pauses found that make more than one track.", color = palette.muted, fontSize = 13.sp)
                        } else if (pausesProblem.isNotEmpty() || search?.state == "error" || search?.state == "none") {
                            ErrorText(pausesProblem.ifEmpty { search?.message.orEmpty() }.ifEmpty { "Couldn't listen for pauses" }, palette)
                            AbsTonalButton("Try again", palette, modifier = Modifier.heightIn(min = 48.dp)) { pauses = null; again++ }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.accentFill)
                                Text("Listening for pauses…", color = palette.muted, fontSize = 14.sp)
                            }
                        }
                    }
                    SplitWay.TIMES -> {
                        EditField(
                            text, { state.times = state.times + (track.id to it) }, "One time per line", palette,
                            placeholder = "0:00 Intro\n1:02:33 Chapter two", singleLine = false, minLines = 4, maxLines = 10,
                        )
                        if (text.isNotBlank()) Text(timesSummary(typed, shown.size), color = palette.muted, fontSize = 13.sp)
                    }
                }
            }
        }
        itemsIndexed(shown) { i, m ->
            Row(
                modifier = Modifier.groupSlice(first = i == 0, last = i == shown.lastIndex, palette)
                    .clickable(onClickLabel = "Play from here", role = Role.Button) { preview.playFrom(track.id, url, (m.start * 1000).toLong()) }
                    .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(m.title.ifBlank { "Part ${i + 1}" }, color = palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(playerClock((m.start * 1000).toLong()), color = palette.accentInk, fontSize = 13.sp)
            }
        }
        if (preview.key == track.id) item(key = "split-player") {
            Column(Modifier.padding(top = 12.dp)) {
                TextButton(onClick = { preview.toggle(track.id, url) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (preview.playing) "Pause" else "Play", color = palette.accentInk)
                }
                PreviewPosition(preview, track.title.ifBlank { track.guess }, track.duration, palette, sections = shown)
            }
        }
    }
}

/** A dialog to pick a track's icon: a picture from the library (or a new drawing), or a number (1 to 100). */
@Composable
internal fun TrackIconPicker(
    api: LanternApi,
    palette: LanternPalette,
    trackTitle: String,
    position: Int,
    iconNum: Int?,
    iconId: String?,
    auto: Boolean,
    onPicture: (TrackIcon) -> Unit,
    onNumber: (Int?) -> Unit,
    onSessionExpired: () -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // Numbers come first only for a chosen number: a new picture is made from the pictures side.
    var pictures by rememberSaveable { mutableStateOf(iconNum == null) }
    var canDraw by remember { mutableStateOf(false) }
    val ai = LocalAiTools.current.of(AiFeature.PICTURES)
    var drawing by remember { mutableStateOf(false) }
    var drawProblem by remember { mutableStateOf("") }
    val search = rememberIconSearch(onSessionExpired) { q, page -> api.fetchCardIcons(q, page).onSuccess { canDraw = it.canDraw } }

    fun picture(icon: TrackIcon) {
        onPicture(icon)
        onClose()
    }

    fun number(n: Int?) {
        onNumber(n)
        onClose()
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Choose an icon for ${trackTitle.ifBlank { "track $position" }}", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LanternSegments(listOf(true to "Pictures", false to "Numbers"), pictures) { pictures = it }
                if (pictures) {
                    IconLibrary(search, palette, enabled = !drawing, cell = 48.dp, onPick = { picture(TrackIcon(it.id, it.url)) })
                    if (canDraw || ai.off) AbsTonalButton(if (drawing) "Making…" else "Make one with AI", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = canDraw && !ai.off && !drawing && trackTitle.isNotBlank()) {
                        drawing = true
                        drawProblem = ""
                        scope.launch {
                            api.drawCardIcon(trackTitle).fold(
                                onSuccess = { icon -> picture(icon) },
                                onFailure = { drawProblem = failText(it, "Couldn't draw the picture. Try again.", onSessionExpired) },
                            )
                            drawing = false
                        }
                    }
                    if (ai.off) {
                        Hint(ai.problem, palette)
                        AiSetupLink(ai, palette)
                    }
                    ErrorText(drawProblem, palette)
                } else {
                    LazyVerticalGrid(columns = GridCells.Adaptive(48.dp), modifier = Modifier.height(280.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items((1..NUMBER_ICON_MAX).toList(), key = { it }) { n ->
                            val on = iconNum == n
                            Box(
                                Modifier.size(48.dp).iconTile(palette)
                                    .then(if (on) Modifier.border(3.dp, palette.accentFill, RoundedCornerShape(10.dp)) else Modifier)
                                    .clickable(role = Role.Button) { number(n) }
                                    .semantics { contentDescription = "Number $n" },
                                contentAlignment = Alignment.Center,
                            ) { Text(n.toString(), color = IconTileInk, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            val chosen = iconNum != null || iconId != null
            TextButton(enabled = chosen, onClick = { number(null) }) {
                Text(if (auto) "Use the picture from its name" else "Use its place in the list (${defaultIconNum(position)})", color = if (chosen) palette.accentInk else palette.muted)
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel", color = palette.accentInk) } },
    )
}
