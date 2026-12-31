package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Podcasts (web `PodcastsView`), a sibling of Free stories: find one by name or open its feed, pick episodes, and follow
 * the download; [onReview] then opens the card page on the draft.
 */
@Composable
internal fun PodcastsPage(
    api: LanternApi,
    palette: LanternPalette,
    back: CardsBack,
    onReview: (DraftStart) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var searched by rememberSaveable { mutableStateOf("") }
    var feedUrl by rememberSaveable { mutableStateOf("") }
    var picked by rememberSaveable { mutableStateOf(listOf<String>()) }
    var filter by rememberSaveable { mutableStateOf("") }
    var shown by rememberSaveable { mutableIntStateOf(EPISODES_PAGE) }
    var jobId by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<PodcastResult>?>(null) }
    var feed by remember { mutableStateOf<PodcastFeed?>(null) }
    var problem by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var again by remember { mutableIntStateOf(0) }
    var starting by remember { mutableStateOf(false) }
    var startProblem by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(false) }

    fun failed(e: Throwable, fallback: String): String {
        if (e is SessionExpired) onSessionExpired()
        return podcastProblem(statusOf(e), detailOf(e), fallback)
    }

    fun open(url: String) {
        feedUrl = url
        picked = emptyList()
        filter = ""
        shown = EPISODES_PAGE
        feed = null
        startProblem = ""
        full = false
    }

    fun closeFeed() {
        open("")
        problem = ""
        // A feed opened by its address has no list to go back to.
        if (isFeedAddress(searched)) searched = ""
    }

    LaunchedEffect(searched, again) {
        if (searched.isEmpty() || isFeedAddress(searched)) { results = null; return@LaunchedEffect }
        loading = true
        problem = ""
        api.searchPodcasts(searched).fold(
            onSuccess = { results = it },
            onFailure = { results = null; problem = failed(it, "The search did not work. Try again.") },
        )
        loading = false
    }
    LaunchedEffect(feedUrl, again) {
        if (feedUrl.isEmpty()) return@LaunchedEffect
        loading = true
        problem = ""
        api.podcastFeed(feedUrl).fold(
            onSuccess = { feed = it },
            onFailure = { feed = null; problem = failed(it, "Couldn't open the podcast. Try again.") },
        )
        loading = false
    }
    SideEffect { back.inner = { if (jobId.isNotEmpty()) { jobId = ""; true } else if (feedUrl.isNotEmpty()) { closeFeed(); true } else false } }
    DisposableEffect(Unit) { onDispose { back.inner = null } }

    if (jobId.isNotEmpty()) {
        SourceMaking(
            api, palette, jobId, feed?.title.orEmpty().ifEmpty { "Podcast" },
            source = "Podcast", doneLabel = "Back to the episodes",
            onJob = { jobId = it }, onReview = onReview, onDone = { jobId = "" }, onSessionExpired = onSessionExpired,
        )
        return
    }

    fun search() {
        val text = query.trim()
        if (text.isEmpty()) return
        problem = ""
        if (isFeedAddress(text)) { searched = text; open(text); again++ } else { searched = text; again++ }
    }

    fun get() {
        starting = true
        startProblem = ""
        scope.launch {
            api.importPodcast(feedUrl, picked).fold(
                onSuccess = { jobId = it },
                onFailure = { startProblem = failed(it, "The download did not start. Try again.") },
            )
            starting = false
        }
    }

    if (feedUrl.isEmpty()) {
        val list = results.orEmpty()
        LazyColumn(modifier = Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(16.dp)) {
            item(key = "pod-head") {
                Column(modifier = Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PageTitle("Podcasts", palette)
                    EditField(query, { query = it.take(2000) }, "Podcast name or feed address", palette)
                    AbsButton("Search", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = query.isNotBlank(), onClick = { search() })
                }
            }
            if (loading) item(key = "pod-loading") { PickWaiting("Searching…", palette) }
            if (problem.isNotEmpty()) item(key = "pod-problem") { PickProblem(problem, palette) { again++ } }
            if (!loading && problem.isEmpty() && results?.isEmpty() == true) item(key = "pod-empty") { EmptyNote("No podcasts found. Try fewer or different words.", palette) }
            itemsIndexed(list, key = { i, r -> "pod-$i-${r.id}" }) { i, r ->
                Row(
                    modifier = Modifier.groupSlice(first = i == 0, last = i == list.lastIndex, palette)
                        .clickable(onClickLabel = "Pick episodes", role = Role.Button) { open(r.feedUrl) }
                        .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PickPicture(api.absUrl(r.coverUrl), 56, palette)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(r.title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val meta = listOf(r.author, episodeCountText(r.episodeCount)).filter { it.isNotBlank() }.joinToString(" · ")
                        if (meta.isNotEmpty()) Text(meta, color = palette.muted, fontSize = 13.sp)
                    }
                    RowChevron(palette)
                }
            }
        }
        return
    }

    val current = feed
    val episodes = current?.episodes.orEmpty()
    val matching = remember(episodes, filter) { filterEpisodes(episodes, filter) }
    val visible = matching.take(shown)
    val dates = remember { DateFormat.getDateInstance() }
    CardPageFrame(
        "Podcasts", "Pick episodes", palette, onBack = { closeFeed() },
        bottom = if (current == null) null else ({
            PickBar(
                pickedSummary(episodes, picked), EPISODES_FULL.takeIf { full }, startProblem, if (starting) "Starting…" else "Get episodes",
                enabled = picked.isNotEmpty() && !starting, palette,
            ) { get() }
        }),
    ) {
        if (loading && current == null) item(key = "feed-loading") { PickWaiting("Opening the podcast…", palette) }
        if (problem.isNotEmpty()) item(key = "feed-problem") { PickProblem(problem, palette) { again++ } }
        if (current != null) item(key = "feed-head") {
            Column(modifier = Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PickTitle(api.absUrl(current.coverUrl), current.title, current.author, palette)
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5, 10).forEach { n ->
                        AbsTonalButton("Newest $n", palette, modifier = Modifier.heightIn(min = 48.dp)) { picked = newestEpisodes(episodes, n); full = false }
                    }
                    AbsTonalButton("Clear", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = picked.isNotEmpty()) { picked = emptyList(); full = false }
                }
                if (episodes.size > EPISODE_FILTER_FROM) EditField(filter, { filter = it; shown = EPISODES_PAGE }, "Filter episodes", palette)
                if (matching.isEmpty()) EmptyNote("No episodes match.", palette)
            }
        }
        pickRows(
            visible.map { e ->
                val meta = listOf(
                    e.date?.let { dates.format(Date((it * 1000).toLong())) }.orEmpty(),
                    e.duration?.takeIf { it > 0 }?.let { trackTimeText(it) }.orEmpty(),
                ).filter { it.isNotEmpty() }.joinToString(" · ")
                PickRow(e.id, e.title, meta)
            },
            picked, palette,
        ) { id ->
            full = id !in picked && picked.size >= EPISODES_MAX
            picked = toggleEpisode(picked, id)
        }
        if (matching.size > visible.size) item(key = "feed-more") {
            AbsTonalButton("Show more", palette, modifier = Modifier.padding(top = 12.dp).fillMaxWidth().heightIn(min = 48.dp)) { shown += EPISODES_PAGE }
        }
        else if (current?.more == true) item(key = "feed-cut") {
            Box(Modifier.padding(top = 12.dp)) { EmptyNote("Only the newest ${episodes.size} episodes are listed.", palette) }
        }
    }
}

// The parts of a list to pick from, shared with the YouTube page.

@Composable
internal fun PickPicture(url: String?, size: Int, palette: LanternPalette) {
    val shape = RoundedCornerShape(10.dp)
    val frame = Modifier.size(size.dp).clip(shape).background(palette.alt)
    if (url != null) AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = frame)
    else Box(frame)
}

/** What the list is: its picture, name and who made it. */
@Composable
internal fun PickTitle(coverUrl: String?, title: String, author: String, palette: LanternPalette) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        PickPicture(coverUrl, 84, palette)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
            if (author.isNotBlank()) Text(author, color = palette.muted, fontSize = 13.sp)
        }
    }
}

/** One line of the list; [off] is why it cannot be picked. */
internal class PickRow(val id: String, val title: String, val meta: String, val off: String? = null)

/** The lines, each with a check box. */
internal fun LazyListScope.pickRows(rows: List<PickRow>, picked: List<String>, palette: LanternPalette, onToggle: (String) -> Unit) {
    itemsIndexed(rows, key = { i, r -> "pick-$i-${r.id}" }) { i, r ->
        val off = r.off != null
        val on = !off && r.id in picked
        Row(
            modifier = Modifier.groupSlice(first = i == 0, last = i == rows.lastIndex, palette)
                .toggleable(value = on, enabled = !off, role = Role.Checkbox) { onToggle(r.id) }
                .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Checkbox(checked = on, onCheckedChange = null, enabled = !off)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(r.title, color = if (off) palette.muted else palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (r.meta.isNotEmpty()) Text(r.meta, color = palette.muted, fontSize = 13.sp)
                if (!r.off.isNullOrEmpty()) Text(r.off, color = palette.muted, fontSize = 13.sp)
            }
        }
    }
}

/** The bar that stays at the bottom: what is picked, and the button that gets it. */
@Composable
internal fun ColumnScope.PickBar(summary: String, note: String?, error: String, label: String, enabled: Boolean, palette: LanternPalette, onGo: () -> Unit) {
    Text(summary, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
    if (note != null) Text(note, color = palette.muted, fontSize = 13.sp)
    ErrorText(error, palette)
    LanternButton(enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = onGo) {
        Text(label, fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun PickWaiting(text: String, palette: LanternPalette) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.accentFill)
        Text(text, color = palette.muted, fontSize = 14.sp)
    }
}

@Composable
internal fun PickProblem(text: String, palette: LanternPalette, onAgain: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ErrorText(text, palette)
        AbsTonalButton("Try again", palette, modifier = Modifier.heightIn(min = 48.dp), onClick = onAgain)
    }
}
