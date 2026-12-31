package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Free sources (web `SourcesView`): search LibriVox or the Internet Archive, make a card from a result.
 * The import job is followed here; when the audio is in, [onReview] opens the Create page on the draft.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourcesPage(
    api: LanternApi,
    palette: LanternPalette,
    onReview: (DraftStart) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var source by rememberSaveable { mutableStateOf(SOURCE_LIST[0].id) }
    var query by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(1) }
    var data by remember { mutableStateOf<SourcePage?>(null) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var starting by remember { mutableStateOf("") }
    var startProblem by remember { mutableStateOf("") }
    var makingJob by rememberSaveable { mutableStateOf("") }
    var makingTitle by rememberSaveable { mutableStateOf("") }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()

    // Waits a moment after typing before it searches.
    LaunchedEffect(query) {
        if (query.trim() != search) delay(350)
        if (query.trim() != search) { search = query.trim(); page = 1 }
    }
    LaunchedEffect(source, search, page, retry) {
        if (search.isEmpty()) { data = null; problem = ""; loading = false; return@LaunchedEffect }
        loading = true
        problem = ""
        api.searchSources(source, search, page).fold(
            onSuccess = { data = it },
            onFailure = {
                if (it is SessionExpired) onSessionExpired()
                problem = searchProblem(source, statusOf(it), detailOf(it)); data = null
            },
        )
        loading = false
    }

    if (makingJob.isNotEmpty()) {
        SourceMaking(
            api, palette, makingJob, makingTitle, source = "Free audio", doneLabel = "Back to the results",
            onJob = { makingJob = it }, onReview = onReview, onDone = { makingJob = "" }, onSessionExpired = onSessionExpired,
        )
        return
    }

    fun make(r: SourceResult) {
        starting = r.id
        startProblem = ""
        scope.launch {
            api.importSource(r.source, r.id).fold(
                onSuccess = { makingTitle = r.title; makingJob = it },
                onFailure = {
                    if (it is SessionExpired) onSessionExpired()
                    startProblem = importProblem(statusOf(it), detailOf(it))
                },
            )
            starting = ""
        }
    }

    val results = data?.results.orEmpty()
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "src-head") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SectionTitle("Free sources", palette)
                EmptyNote("Find free audio and turn it into a card. Both sources hold public-domain or openly licensed audio.", palette)
            }
        }
        item(key = "src-search") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                EditField(query, { query = it.take(200) }, "Search a title or an author", palette)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SOURCE_LIST.forEach { s ->
                        LanternChip(s.name, selected = source == s.id) { if (source != s.id) { source = s.id; page = 1; data = null } }
                    }
                }
            }
        }
        if (startProblem.isNotEmpty()) item(key = "src-start-problem") { ErrorText(startProblem, palette) }
        if (problem.isNotEmpty()) item(key = "src-problem") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ErrorText(problem, palette)
                AbsTonalButton("Try again", palette) { retry++ }
            }
        }
        if (search.isEmpty() && problem.isEmpty()) item(key = "src-hint") { EmptyNote("Type a title or an author to search ${sourceName(source)}.", palette) }
        if (loading && data == null && problem.isEmpty() && search.isNotEmpty()) item(key = "src-loading") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.accentFill)
                Text("Searching ${sourceName(source)}…", color = palette.muted, fontSize = 14.sp)
            }
        }
        if (search.isNotEmpty() && !loading && problem.isEmpty() && data != null && results.isEmpty()) item(key = "src-empty") { EmptyNote(searchEmptyMessage(source, search), palette) }
        items(results, key = { "src-${it.source}-${it.id}" }) { r ->
            ResultRow(r, palette, busy = starting.isNotEmpty(), starting = starting == r.id, stale = loading) { make(r) }
        }
        val d = data
        if (d != null && (page > 1 || d.hasMore)) item(key = "src-pager") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                AbsTonalButton("Previous", palette, enabled = page > 1 && !loading) { page -= 1; scope.launch { listState.animateScrollToItem(0) } }
                Text("Page $page", color = palette.muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                AbsTonalButton("Next", palette, enabled = d.hasMore && !loading) { page += 1; scope.launch { listState.animateScrollToItem(0) } }
            }
        }
    }
}

@Composable
private fun ResultRow(r: SourceResult, palette: LanternPalette, busy: Boolean, starting: Boolean, stale: Boolean, onMake: () -> Unit) {
    Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            val shape = RoundedCornerShape(10.dp)
            if (r.coverUrl != null) AsyncImage(
                model = r.coverUrl, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.size(width = 64.dp, height = 96.dp).clip(shape).background(palette.alt),
            ) else Box(Modifier.size(width = 64.dp, height = 96.dp).clip(shape).background(palette.alt))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(r.title, color = if (stale) palette.muted else palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val meta = resultMeta(r)
                if (meta.isNotEmpty()) Text(meta, color = palette.muted, fontSize = 13.sp)
                if (r.description.isNotBlank()) Text(r.description.trim(), color = palette.muted, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        AbsButton(if (starting) "Starting…" else "Make a card", palette, modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = onMake)
    }
}

/**
 * The import job: progress and Cancel; when the audio is in, the Create page opens on it. When some files did not
 * download, they are named first, with a way to try them again.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceMaking(
    api: LanternApi,
    palette: LanternPalette,
    jobId: String,
    title: String,
    /** The heading once it has stopped. */
    source: String,
    doneLabel: String,
    /** The job to follow instead, after "Try again". */
    onJob: (String) -> Unit,
    onReview: (DraftStart) -> Unit,
    onDone: () -> Unit,
    onSessionExpired: () -> Unit,
    /** Said under the progress bar. */
    waitNote: String = "You can leave this page. Find the audio under Cards when it is ready.",
) {
    val scope = rememberCoroutineScope()
    var job by remember(jobId) { mutableStateOf<ImportJob?>(null) }
    var problem by remember(jobId) { mutableStateOf("") }
    var note by remember(jobId) { mutableStateOf("") }
    var busy by remember(jobId) { mutableStateOf(false) }
    val review by rememberUpdatedState(onReview)

    LaunchedEffect(jobId) {
        while (true) {
            api.fetchAbsJob(jobId).fold(
                onSuccess = { job = it; problem = "" },
                onFailure = { problem = failText(it, "Couldn't check on the download", onSessionExpired) },
            )
            val j = job
            if (j != null && !isRunning(j)) {
                if (jobFailedFiles(j).isEmpty()) sourceDraft(j)?.let { review(it) }
                break
            }
            delay(1000)
        }
    }
    val j = job
    val running = j == null || isRunning(j)

    fun tryAgain() {
        busy = true
        note = ""
        scope.launch {
            api.retrySourceJob(jobId).fold(
                onSuccess = onJob,
                onFailure = { note = failText(it, "Couldn't try again", onSessionExpired) },
            )
            busy = false
        }
    }

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "making") {
            Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionTitle(if (running) "Getting the audio" else source, palette)
                ErrorText(problem.ifEmpty { note }, palette)
                Text(title, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                if (running) {
                    LinearProgressIndicator(progress = { (j?.let { percent(it) } ?: 0) / 100f }, modifier = Modifier.fillMaxWidth(), color = palette.accentFill, trackColor = palette.alt)
                    Text(j?.let { jobStatusText(it) } ?: "Getting ready", color = palette.ink, fontSize = 14.sp)
                    j?.note?.let { Text(it, color = palette.ink, fontSize = 14.sp) }
                    EmptyNote(waitNote, palette)
                    AbsTonalButton(if (busy) "Stopping…" else "Cancel", palette, enabled = !busy) {
                        busy = true
                        note = ""
                        scope.launch {
                            api.cancelAbsJob(jobId).fold(
                                onSuccess = { job = it },
                                onFailure = { note = failText(it, "Couldn't stop it", onSessionExpired) },
                            )
                            busy = false
                        }
                    }
                } else if (j != null) {
                    val draft = sourceDraft(j)
                    val missed = jobFailedFiles(j)
                    if (missed.isNotEmpty()) {
                        Text(failedHeading(missed.size, jobFileCount(j)), color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        missed.forEach { f ->
                            Column {
                                Text(f.title, color = palette.ink, fontSize = 14.sp)
                                if (f.message.isNotBlank()) Text(f.message, color = palette.muted, fontSize = 13.sp)
                            }
                        }
                    } else if (draft == null) {
                        Text(jobProblem(j).ifEmpty { jobStatusText(j) }, color = if (j.status == "done") palette.dangerInk else palette.ink, fontSize = 14.sp)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (draft != null) {
                            if (missed.isNotEmpty()) AbsTonalButton("Try those again", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = !busy) { tryAgain() }
                            AbsButton("Review and make", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = !busy) { onReview(draft) }
                        } else {
                            if (canRetryAll(j)) AbsButton("Try again", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = !busy) { tryAgain() }
                            AbsTonalButton(doneLabel, palette, modifier = Modifier.heightIn(min = 48.dp), onClick = onDone)
                        }
                    }
                }
            }
        }
    }
}
