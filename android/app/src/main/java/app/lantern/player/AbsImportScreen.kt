package app.lantern.player

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val NEW_COLLECTION = "__new"

/**
 * The import flow (web `AbsImport`): review the picked books with the AI's suggestions, then make the cards in the
 * background and watch the job. [onClose] goes back to the book browser.
 */
@Composable
internal fun AbsImportScreen(api: LanternApi, palette: LanternPalette, start: AbsImportStart, onClose: () -> Unit, onSessionExpired: () -> Unit) {
    var jobId by remember { mutableStateOf((start as? AbsImportStart.Job)?.id.orEmpty()) }
    // What was chosen for each book (track titles and icons, a picture), put on the cards once they exist.
    var choices by remember { mutableStateOf<Map<String, BookChoices>>(emptyMap()) }
    if (jobId.isNotEmpty()) {
        AbsJobView(api, palette, jobId, choices, onNew = { jobId = it }, onClose = onClose, onSessionExpired = onSessionExpired)
    } else if (start is AbsImportStart.Review) {
        AbsReview(api, palette, start.source, start.items, onStarted = { id, chosen -> choices = chosen; jobId = id }, onBack = onClose, onSessionExpired = onSessionExpired)
    }
}

@Composable
private fun CollectionPicker(label: String, choice: CollectionChoice, collections: List<AbsNamed>, palette: LanternPalette, onChange: (CollectionChoice) -> Unit) {
    val value = when (choice) {
        is CollectionChoice.Existing -> choice.id
        is CollectionChoice.New -> NEW_COLLECTION
        CollectionChoice.None -> ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AbsPicker(label, listOf("" to "No collection") + collections.map { it.id to it.name } + (NEW_COLLECTION to "New collection…"), value, palette) {
            onChange(when (it) { "" -> CollectionChoice.None; NEW_COLLECTION -> CollectionChoice.New(""); else -> CollectionChoice.Existing(it) })
        }
        if (choice is CollectionChoice.New) EditField(choice.name, { onChange(CollectionChoice.New(it.take(60))) }, "New collection name", palette)
    }
}

@Composable
private fun AbsReview(
    api: LanternApi,
    palette: LanternPalette,
    source: AbsSource,
    picked: List<AbsItem>,
    onStarted: (jobId: String, choices: Map<String, BookChoices>) -> Unit,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var data by remember { mutableStateOf<SuggestResponse?>(null) }
    val textAi = LocalAiTools.current.of(AiFeature.TEXT)
    var rows by remember { mutableStateOf<List<ReviewRow>>(emptyList()) }
    var households by remember { mutableStateOf<List<HouseholdShares>>(emptyList()) }
    var share by remember { mutableStateOf(EVERYONE) }
    var batch by remember { mutableStateOf<CollectionChoice>(CollectionChoice.None) }
    var batchLanguage by remember { mutableStateOf("") }
    var facets by remember { mutableStateOf(CardFacets()) }
    var problem by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    // The tracks each book will have, and the titles typed for them, by book.
    var tracks by remember { mutableStateOf<Map<String, List<PreviewTrack>>>(emptyMap()) }
    var titles by remember { mutableStateOf<Map<String, TrackTitles>>(emptyMap()) }
    // Icons picked for tracks and pictures picked for books, by book; sent once the cards exist.
    var icons by remember { mutableStateOf<Map<String, Map<Int, TrackIconPick>>>(emptyMap()) }
    var pictures by remember { mutableStateOf<Map<String, PickedPicture>>(emptyMap()) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(source.id) {
        // Only suggestions: the form still works without the facets.
        api.fetchCardFacets().onSuccess { facets = it }
        val suggested = api.suggestAbsImport(source.id, picked.map { it.id })
        val sharing = api.fetchSharing()
        suggested.fold(
            onSuccess = { s ->
                data = s
                rows = initialRows(picked, s)
                tracks = initialTracks(s)
                households = sharing.getOrDefault(emptyList())
            },
            onFailure = { problem = failText(it, "Couldn't read the books", onSessionExpired) },
        )
    }

    fun edit(id: String, change: (ReviewRow) -> ReviewRow) { rows = rows.map { if (it.itemId == id) change(it) else it } }
    fun acceptTitles(row: ReviewRow) {
        val loaded = tracks[row.itemId] ?: return
        titles = titles + (row.itemId to applySuggestedTitles(loaded, titles[row.itemId].orEmpty(), row.trackTitles))
    }

    val ready = readyRows(rows)
    val suggestions = suggestionCount(rows)

    fun submit() {
        busy = true
        problem = ""
        scope.launch {
            val chosen = ready.mapNotNull { r ->
                val c = bookChoices(tracks[r.itemId].orEmpty(), titles[r.itemId].orEmpty(), icons[r.itemId].orEmpty(), pictures[r.itemId])
                if (c.isEmpty) null else r.itemId to c
            }.toMap()
            api.startAbsImport(source.id, jobItems(rows), collectionBody(batch), householdsBody(share)).fold(
                onSuccess = { onStarted(it.id, chosen) },
                onFailure = { problem = failText(it, "Couldn't start the import", onSessionExpired); busy = false },
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "rv-head") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Text("Make cards from ${source.name}", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, fontFamily = HeadingFont, modifier = Modifier.weight(1f))
                AbsTonalButton("Back", palette, onClick = onBack)
            }
        }
        if (problem.isNotEmpty()) item(key = "rv-problem") { ErrorText(problem, palette) }
        val d = data
        if (d == null) {
            if (problem.isEmpty()) item(key = "rv-loading") { EmptyNote("Reading ${countText(picked.size, "book")} and asking for suggestions…", palette) }
            return@LazyColumn
        }
        item(key = "rv-status") {
            Text(
                if (d.aiReady) "AI suggestions are on. $suggestions of ${countText(rows.size, "book")} ${if (suggestions == 1) "has" else "have"} a suggestion. Nothing changes until you accept it."
                else "${if (textAi.off) "AI isn't ready" else "Automatic AI suggestions are off"}, so details come from Audiobookshelf. You can type your own below.",
                color = palette.muted, fontSize = 13.sp,
            )
            if (!d.aiReady && textAi.state != AiState.NONE) AiSetupLink(textAi, palette, text = if (textAi.off) textAi.linkText else "AI settings")
        }
        item(key = "rv-batch") {
            val languages = (facets.languages + d.languages).distinct()
            EditGroup("For all the books", palette) {
                AbsButton("Accept all suggestions", palette, modifier = Modifier.fillMaxWidth(), enabled = suggestions > 0) {
                    rows.forEach { acceptTitles(it) }
                    rows = acceptAll(rows)
                }
                CollectionPicker("One collection for all", batch, d.collections, palette) { batch = it }
                AbsTonalButton("Set collection for all", palette, modifier = Modifier.fillMaxWidth()) { rows = setCollectionForAll(rows, batch) }
                SuggestField("One language for all", batchLanguage, mergeOptions(languages), "English", false, palette) { batchLanguage = it.take(50) }
                AbsTonalButton("Set language for all", palette, modifier = Modifier.fillMaxWidth(), enabled = batchLanguage.isNotBlank()) { rows = setLanguageForAll(rows, batchLanguage.trim()) }
            }
        }
        if (rows.isEmpty()) item(key = "rv-empty") { EmptyNote("No books to review.", palette) }
        items(rows, key = { "rv-${it.itemId}" }) { row ->
            ReviewItem(
                api, palette, source.id, row, d, categories = (facets.categories + d.categories).distinct(), languages = (facets.languages + d.languages).distinct(),
                loaded = tracks[row.itemId], typed = titles[row.itemId].orEmpty(), picks = icons[row.itemId].orEmpty(), picture = pictures[row.itemId],
                onLoaded = { tracks = tracks + (row.itemId to it) },
                onTyped = { titles = titles + (row.itemId to it) },
                onPicks = { icons = icons + (row.itemId to it) },
                onPicture = { p -> pictures = if (p == null) pictures - row.itemId else pictures + (row.itemId to p) },
                onChange = { c -> edit(row.itemId, c) },
                onUseSuggestion = { acceptTitles(row); edit(row.itemId) { applySuggestion(it) } },
                onSessionExpired = onSessionExpired,
            )
        }
        item(key = "rv-share") { ShareRow(households, share, palette) { share = it } }
        item(key = "rv-go") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!share.all && share.ids.isEmpty()) EmptyNote("Not shared with any family: the cards stay hidden until you share them.", palette)
                AbsButton(if (busy) "Starting…" else "Make ${countText(ready.size, "card")}", palette, modifier = Modifier.fillMaxWidth(), enabled = !busy && ready.isNotEmpty()) { submit() }
            }
        }
    }
}

@Composable
private fun ReviewItem(
    api: LanternApi,
    palette: LanternPalette,
    sourceId: String,
    row: ReviewRow,
    data: SuggestResponse,
    categories: List<String>,
    languages: List<String>,
    loaded: List<PreviewTrack>?,
    typed: TrackTitles,
    picks: Map<Int, TrackIconPick>,
    picture: PickedPicture?,
    onLoaded: (List<PreviewTrack>) -> Unit,
    onTyped: (TrackTitles) -> Unit,
    onPicks: (Map<Int, TrackIconPick>) -> Unit,
    onPicture: (PickedPicture?) -> Unit,
    onChange: ((ReviewRow) -> ReviewRow) -> Unit,
    onUseSuggestion: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val out = row.skipped || row.problem != null
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier.fillMaxWidth().clip(shape).background(palette.surface)
            .border(if (out) 1.dp else 2.dp, if (out) palette.border else palette.accentFill, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            AsyncImage(
                model = picture?.uri ?: row.coverUrl, contentDescription = if (picture != null) "The picture you chose" else "The book's cover", contentScale = ContentScale.Crop,
                modifier = Modifier.size(width = 64.dp, height = 96.dp).clip(RoundedCornerShape(10.dp)).background(palette.alt),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(row.title.ifBlank { "Book" }, color = if (out) palette.muted else palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, fontFamily = HeadingFont, maxLines = 2)
                if (row.author.isNotBlank()) Text(row.author, color = palette.muted, fontSize = 13.sp, maxLines = 1)
                Text(
                    if (row.problem != null) "Can't be made" else if (row.skipped) "Left out" else "Will be made",
                    color = if (out) palette.muted else palette.okInk, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
                if (row.problem == null) AbsTonalButton(if (row.skipped) "Include again" else "Leave out", palette, danger = !row.skipped) { onChange { it.copy(skipped = !it.skipped) } }
            }
        }
        row.problem?.let { ErrorText("$it This book will be left out.", palette) }
        if (!out) {
            if (row.suggestion != null || hasSuggestion(row)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (row.suggestion != null) Text("AI", color = palette.accentInk, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    if (hasSuggestion(row)) AbsTonalButton("Use suggestion", palette, onClick = onUseSuggestion)
                }
            }
            PictureChooser(palette, picture, onPicture)
            EditField(row.title, { v -> onChange { it.copy(title = v.take(300)) } }, "Title", palette)
            EditField(row.author, { v -> onChange { it.copy(author = v.take(300)) } }, "Author", palette)
            SuggestField("Category", row.category, mergeOptions(categories), null, false, palette) { v -> onChange { it.copy(category = v.take(100)) } }
            SuggestField("Age", row.age, mergeOptions(data.ageRanges), "4-7", false, palette) { v -> onChange { it.copy(age = v.take(50)) } }
            SuggestField("Language", row.language, mergeOptions(languages), "English", false, palette) { v -> onChange { it.copy(language = v.take(50)) } }
            CollectionPicker("Collection", row.collection, data.collections, palette) { c -> onChange { it.copy(collection = c) } }
            EditField(row.description, { v -> onChange { it.copy(description = v.take(5000)) } }, "Description", palette, singleLine = false, minLines = 3, maxLines = 8)
            TrackEditor(api, palette, sourceId, row, loaded, typed, picks, onLoaded, onTyped, onPicks, onSessionExpired)
            if (row.suggestion == null && row.aiError != null) EmptyNote("No AI suggestion: ${row.aiError}", palette)
            if (row.trackError != null) EmptyNote("No track name suggestions: ${row.trackError}", palette)
        }
        if (out && row.problem == null) EmptyNote("Left out of this batch.", palette)
    }
}

/** The book's cover, with a way to use another picture instead. It is put on the card after the card is made. */
@Composable
private fun PictureChooser(palette: LanternPalette, picture: PickedPicture?, onPicture: (PickedPicture?) -> Unit) {
    val context = LocalContext.current
    var problem by remember { mutableStateOf("") }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val (mime, size) = pickedInfo(context, uri)
        problem = artProblem(mime, size)
        if (problem.isEmpty()) onPicture(PickedPicture(uri.toString(), mime ?: "image/jpeg"))
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AbsTonalButton("Change picture", palette) { chooser.launch("image/*") }
            if (picture != null) AbsTonalButton("Use the book's cover", palette) { problem = ""; onPicture(null) }
        }
        if (picture != null) EmptyNote("Your picture goes on the card once it is made.", palette)
        ErrorText(problem, palette)
    }
}

/** "Tracks (N)": loads the tracks the card will have when opened, then types new titles and picks icons. Empty boxes keep each track's own title. */
@Composable
private fun TrackEditor(
    api: LanternApi,
    palette: LanternPalette,
    sourceId: String,
    row: ReviewRow,
    loaded: List<PreviewTrack>?,
    typed: TrackTitles,
    picks: Map<Int, TrackIconPick>,
    onLoaded: (List<PreviewTrack>) -> Unit,
    onTyped: (TrackTitles) -> Unit,
    onPicks: (Map<Int, TrackIconPick>) -> Unit,
    onSessionExpired: () -> Unit,
) {
    // Suggested names are shown open, so they are seen before they are accepted.
    var open by remember { mutableStateOf(row.trackTitles.isNotEmpty()) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf<PreviewTrack?>(null) }
    val pending = if (loaded == null) emptyList() else pendingTracks(loaded, typed, row.trackTitles)
    val latest by rememberUpdatedState(loaded)

    // The title of a one-file book's track follows the book's title: load again, keeping what was typed. Not on first show.
    var shownTitle by remember { mutableStateOf(row.title) }
    LaunchedEffect(row.title) {
        if (shownTitle == row.title) return@LaunchedEffect
        delay(600)
        shownTitle = row.title
        val current = latest ?: return@LaunchedEffect
        api.previewAbsTracks(sourceId, row.itemId, row.title).onSuccess { onLoaded(withLoadedTracks(current, it)) }
    }
    LaunchedEffect(open) {
        if (!open || loaded != null) return@LaunchedEffect
        loading = true
        problem = ""
        api.previewAbsTracks(sourceId, row.itemId, row.title).fold(
            onSuccess = { onLoaded(it) },
            onFailure = { problem = failText(it, "Couldn't load the tracks", onSessionExpired) },
        )
        loading = false
    }

    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = Modifier.fillMaxWidth().clip(shape).background(palette.bg).border(1.dp, palette.border, shape),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }
                .clickable(onClickLabel = if (open) "Hide the tracks" else "Show the tracks", role = Role.Button) { open = !open }
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Tracks${if (loaded != null) " (${loaded.size})" else ""}", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, fontFamily = HeadingFont)
                if (pending.isNotEmpty()) Text("${pending.size} new ${if (pending.size == 1) "name" else "names"} suggested", color = palette.accentInk, fontSize = 12.sp)
            }
            Text(if (open) "▴" else "▾", color = palette.accentInk, fontSize = 16.sp, modifier = Modifier.clearAndSetSemantics { })
        }
        if (open) Column(modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (pending.isNotEmpty() && loaded != null) AbsTonalButton("Use suggested names", palette) { onTyped(applySuggestedTitles(loaded, typed, row.trackTitles)) }
            if (loading) EmptyNote("Loading the tracks…", palette)
            ErrorText(problem, palette)
            loaded?.forEach { t ->
                val now = typed[t.num].orEmpty().trim()
                val pick = picks[t.num]
                val icon = trackIconModel(t, pick)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(palette.alt)) {
                            if (icon != null) AsyncImage(model = icon, contentDescription = "Icon for track ${t.num}", modifier = Modifier.size(40.dp))
                        }
                        Box(Modifier.weight(1f)) {
                            EditField(typed[t.num].orEmpty(), { v -> onTyped(typed + (t.num to v.take(200))) }, "Track ${t.num}", palette, placeholder = t.title)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AbsTonalButton(if (pick != null) "Change icon" else "Choose icon", palette) { picking = t }
                        if (pick != null) AbsTonalButton("Remove", palette) { onPicks(withIconPick(picks, t.num, null)) }
                        if (typed[t.num].orEmpty().isNotEmpty()) AbsTonalButton("Reset", palette) { onTyped(typed + (t.num to "")) }
                    }
                    if (pick is TrackIconPick.Upload) EmptyNote("Your own icon: ${pick.name}", palette)
                    if (now.isNotEmpty() && now != t.title) EmptyNote("Was: ${t.title}", palette)
                    if (pending.contains(t)) EmptyNote("Now: ${t.title}. Suggested: ${row.trackTitles[t.num.toString()]}", palette)
                }
            }
        }
    }
    picking?.let { track ->
        IconPicker(
            trackTitle = track.title, canRemove = picks.containsKey(track.num), api = api, palette = palette, onSessionExpired = onSessionExpired,
            removeLabel = "Back to the number icon",
            apply = { choice ->
                val pick = when (choice) {
                    is IconChoice.Library -> TrackIconPick.Library(choice.id, choice.url)
                    is IconChoice.Upload -> TrackIconPick.Upload(choice.uri.toString(), choice.uri.lastPathSegment?.substringAfterLast('/') ?: "icon.png")
                    IconChoice.Remove -> null
                }
                onPicks(withIconPick(picks, track.num, pick))
                Result.success(Unit)
            },
            onDone = { picking = null }, onClose = { picking = null },
        )
    }
}

@Composable
private fun ShareRow(households: List<HouseholdShares>, choice: HouseholdChoice, palette: LanternPalette, onChange: (HouseholdChoice) -> Unit) {
    EditGroup("Share with", palette) {
        LanternCheckRow(
            choice.all, { onChange(if (it) EVERYONE else HouseholdChoice(false, emptyList())) },
            Modifier.fillMaxWidth(), colors = absCheckColors(palette),
        ) {
            Column {
                Text("All families", color = palette.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                if (choice.all) Text("Every family sees the new cards. Untick to choose.", color = palette.muted, fontSize = 12.sp)
            }
        }
        households.forEach { h ->
            val on = choice.all || h.id in choice.ids
            LanternCheckRow(
                on, { onChange(toggleHousehold(choice, h.id, it)) },
                Modifier.fillMaxWidth(), enabled = !choice.all, colors = absCheckColors(palette),
            ) {
                Text(h.name, color = if (choice.all) palette.muted else palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                if (choice.all) Text("Always shared", color = palette.muted, fontSize = 12.sp)
            }
        }
    }
}

/** The running (or finished) import: progress, a line for each book, cancel, and a retry for the books that failed. */
@Composable
private fun AbsJobView(
    api: LanternApi,
    palette: LanternPalette,
    jobId: String,
    choices: Map<String, BookChoices>,
    onNew: (String) -> Unit,
    onClose: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var job by remember(jobId) { mutableStateOf<ImportJob?>(null) }
    var problem by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // What was chosen for each book (titles, icons, picture): "saving", "done" or what failed. Tried once on their own; a failure can be retried by hand.
    var trackState by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val tried = remember { mutableSetOf<String>() }
    val scope = rememberCoroutineScope()
    val running = job == null || job?.status == "running"

    LaunchedEffect(jobId, running) {
        if (!running) return@LaunchedEffect
        while (true) {
            api.fetchAbsJob(jobId).fold(
                onSuccess = { job = it; problem = "" },
                onFailure = { problem = failText(it, "Couldn't read the import", onSessionExpired) },
            )
            delay(1000)
        }
    }

    fun sendChoices(itemId: String, slug: String, c: BookChoices) {
        tried += itemId
        trackState = trackState + (itemId to "saving")
        scope.launch {
            val failed = mutableListOf<String>()
            fun note(part: String, r: Result<*>) { r.exceptionOrNull()?.let { failed += "$part (${friendlyError(it, "failed")})" } }
            if (c.titles.isNotEmpty()) note("track titles", api.saveTrackTitles(slug, c.titles))
            for ((num, pick) in c.icons.toSortedMap()) {
                note("icon for track $num", when (pick) {
                    is TrackIconPick.Library -> api.setTrackIcon(slug, num, pick.id)
                    is TrackIconPick.Upload -> api.uploadTrackIcon(context, slug, num, android.net.Uri.parse(pick.uri))
                })
            }
            c.picture?.let { note("picture", api.uploadCardArt(context, slug, android.net.Uri.parse(it.uri), it.mime)) }
            trackState = trackState + (itemId to if (failed.isEmpty()) "done" else failed.joinToString(", "))
        }
    }
    LaunchedEffect(job) {
        val j = job ?: return@LaunchedEffect
        for ((itemId, slug, c) in choicesToApply(j.results, choices, tried)) sendChoices(itemId, slug, c)
    }

    fun act(work: suspend () -> Unit) {
        busy = true
        problem = ""
        scope.launch {
            try { work() } catch (e: Exception) { problem = failText(e, "That did not work", onSessionExpired) }
            busy = false
        }
    }

    val j = job
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "job-head") { Text("Making cards", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, fontFamily = HeadingFont) }
        if (problem.isNotEmpty()) item(key = "job-problem") { ErrorText(problem, palette) }
        if (j == null) {
            if (problem.isEmpty()) item(key = "job-loading") { EmptyNote("Loading…", palette) }
            return@LazyColumn
        }
        item(key = "job-progress") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinearProgressIndicator(progress = { percent(j) / 100f }, modifier = Modifier.fillMaxWidth())
                Text(jobSummary(j), color = palette.ink, fontSize = 14.sp)
            }
        }
        items(j.results, key = { "job-${it.itemId}" }) { r ->
            Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(r.title.ifBlank { r.itemId }, color = palette.ink, fontWeight = FontWeight.Bold)
                val line = when (r.status) {
                    "created" -> "Card ${r.cardId.orEmpty()} made."
                    "exists" -> "Already a card."
                    else -> "Not made."
                }
                Text("$line ${r.message.orEmpty()}".trim(), color = if (r.status == "error") palette.dangerInk else palette.muted, fontSize = 12.sp)
                val state = trackState[r.itemId]
                if (r.status == "created" && choices.containsKey(r.itemId) && state != null) when (state) {
                    "saving" -> EmptyNote("Saving your track titles, icons and picture…", palette)
                    "done" -> EmptyNote("Your track titles, icons and picture are saved.", palette)
                    else -> {
                        ErrorText("The card was made, but these were not saved: $state", palette)
                        val slug = r.slug
                        if (slug != null) AbsTonalButton("Try again", palette) { sendChoices(r.itemId, slug, choices.getValue(r.itemId)) }
                    }
                }
            }
        }
        item(key = "job-actions") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (j.status == "running") {
                    AbsTonalButton("Cancel", palette, enabled = !busy) { act { job = api.cancelAbsJob(jobId).getOrThrow() } }
                } else {
                    val retry = retryBody(j)
                    if (retry.items.isNotEmpty()) {
                        AbsTonalButton(
                            if (j.status == "done") "Try ${countText(retry.items.size, "failed book")} again" else "Make the ${countText(retry.items.size, "book")} left",
                            palette, enabled = !busy,
                        ) { act { onNew(api.retryAbsImport(retry).getOrThrow().id) } }
                    }
                    AbsButton("Back to the books", palette, onClick = onClose)
                }
            }
        }
    }
}
