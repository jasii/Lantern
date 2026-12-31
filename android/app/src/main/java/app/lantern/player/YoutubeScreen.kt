package app.lantern.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * YouTube (web `YouTubeView`), a sibling of Podcasts: paste a link, pick videos, and follow the download; [onReview]
 * then opens the card page on the draft. A [shared] link fills the field and is looked up; nothing is downloaded
 * until the button is pressed.
 */
@Composable
internal fun YoutubePage(
    api: LanternApi,
    palette: LanternPalette,
    back: CardsBack,
    shared: String?,
    onSharedTaken: () -> Unit,
    onReview: (DraftStart) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var link by rememberSaveable { mutableStateOf("") }
    // The link whose list is open; empty on the first page.
    var asked by rememberSaveable { mutableStateOf("") }
    var picked by rememberSaveable { mutableStateOf(listOf<String>()) }
    // The link the first ticks were set for, so a list read again (a turn of the phone) keeps the person's own.
    var ticked by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("") }
    var shown by rememberSaveable { mutableIntStateOf(EPISODES_PAGE) }
    var jobId by rememberSaveable { mutableStateOf("") }
    var list by remember { mutableStateOf<YoutubeList?>(null) }
    var problem by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var again by remember { mutableIntStateOf(0) }
    var starting by remember { mutableStateOf(false) }
    var startProblem by remember { mutableStateOf("") }

    fun failed(e: Throwable, fallback: String): String {
        if (e is SessionExpired) onSessionExpired()
        return podcastProblem(statusOf(e), detailOf(e), fallback)
    }

    fun open(url: String) {
        asked = url
        picked = emptyList()
        ticked = ""
        filter = ""
        shown = EPISODES_PAGE
        list = null
        problem = ""
        startProblem = ""
        again++
    }

    LaunchedEffect(shared) {
        if (shared != null) {
            jobId = ""
            link = shared
            open(shared)
            onSharedTaken()
        }
    }
    LaunchedEffect(asked, again) {
        if (asked.isEmpty()) { loading = false; return@LaunchedEffect }
        loading = true
        problem = ""
        api.youtubeList(asked).fold(
            onSuccess = {
                list = it
                if (ticked != asked) {
                    picked = initialVideoPicks(it.videos)
                    ticked = asked
                }
            },
            onFailure = { list = null; problem = failed(it, "Couldn't open that link. Try again.") },
        )
        loading = false
    }
    SideEffect { back.inner = { if (jobId.isNotEmpty()) { jobId = ""; true } else if (asked.isNotEmpty()) { open(""); true } else false } }
    DisposableEffect(Unit) { onDispose { back.inner = null } }

    if (jobId.isNotEmpty()) {
        SourceMaking(
            api, palette, jobId, list?.title.orEmpty().ifEmpty { "YouTube" },
            source = "YouTube", doneLabel = "Back to the videos",
            onJob = { jobId = it }, onReview = onReview, onDone = { jobId = "" }, onSessionExpired = onSessionExpired,
            waitNote = "This can take a while. You can leave this page.",
        )
        return
    }

    fun get() {
        starting = true
        startProblem = ""
        scope.launch {
            // In the list's order, whatever order they were ticked in.
            val ids = list?.videos.orEmpty().map { it.id }.filter { it in picked }.distinct()
            api.importYoutube(asked, ids).fold(
                onSuccess = { jobId = it },
                onFailure = { startProblem = failed(it, "The download did not start. Try again.") },
            )
            starting = false
        }
    }

    if (asked.isEmpty()) {
        LazyColumn(modifier = Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(16.dp)) {
            item(key = "yt-head") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PageTitle("YouTube", palette)
                    EditField(link, { link = it.take(2000) }, "YouTube link", palette)
                    AbsButton("Find", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = link.isNotBlank(), onClick = { open(link.trim()) })
                }
            }
        }
        return
    }

    val current = list
    val videos = current?.videos.orEmpty()
    val matching = remember(videos, filter) { filterVideos(videos, filter) }
    val visible = matching.take(shown)
    CardPageFrame(
        "YouTube", "Pick videos", palette, onBack = { open("") },
        bottom = if (current == null) null else ({
            PickBar(
                videosSummary(videos, picked), null, startProblem, if (starting) "Starting…" else "Get audio",
                enabled = picked.isNotEmpty() && !starting, palette,
            ) { get() }
        }),
    ) {
        if (loading && current == null) item(key = "yt-loading") { PickWaiting("Looking it up…", palette) }
        if (problem.isNotEmpty()) item(key = "yt-problem") { PickProblem(problem, palette) { again++ } }
        if (current != null) item(key = "yt-list-head") {
            Column(modifier = Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PickTitle(api.absUrl(current.coverUrl), current.title, current.author, palette)
                @OptIn(ExperimentalLayoutApi::class)
                if (videos.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AbsTonalButton("All", palette, modifier = Modifier.heightIn(min = 48.dp)) { picked = allVideoPicks(videos) }
                    AbsTonalButton("Clear", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = picked.isNotEmpty()) { picked = emptyList() }
                }
                if (videos.size > EPISODE_FILTER_FROM) EditField(filter, { filter = it; shown = EPISODES_PAGE }, "Filter videos", palette)
                if (matching.isEmpty()) EmptyNote("No videos match.", palette)
            }
        }
        pickRows(
            visible.map { v ->
                PickRow(
                    v.id, v.title, v.duration?.takeIf { it > 0 }?.let { trackTimeText(it) }.orEmpty(),
                    off = if (v.available) null else v.reason,
                )
            },
            picked, palette,
        ) { id -> picked = toggleVideo(picked, id) }
        if (matching.size > visible.size) item(key = "yt-more") {
            AbsTonalButton("Show more", palette, modifier = Modifier.padding(top = 12.dp).fillMaxWidth().heightIn(min = 48.dp)) { shown += EPISODES_PAGE }
        }
        else if (current?.more == true) item(key = "yt-cut") {
            Box(Modifier.padding(top = 12.dp)) { EmptyNote("Showing the first ${videos.size}.", palette) }
        }
    }
}
