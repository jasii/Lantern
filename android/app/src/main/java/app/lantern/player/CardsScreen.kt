package app.lantern.player

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.Podcasts
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Lets the top bar's back arrow and the system back button ask the Cards screen to step back first.
 * [handle] answers true when the screen took it (went to the start screen, or asked before throwing a card away).
 */
class CardsBack {
    var handler: (() -> Boolean)? = null

    /** The pages inside a page step back first. */
    var inner: (() -> Boolean)? = null
    fun handle(): Boolean = inner?.invoke() == true || handler?.invoke() == true
}

/**
 * The place to make cards (web `CardsView`). The server admin gets a jobs strip, the cards waiting for approval, their
 * unfinished cards and a row for each way. A parent whose family may add cards gets the strip, their unfinished cards,
 * "Files" and the cards they sent; the server admin's routes are never called for them.
 */
@Composable
fun CardsScreen(
    api: LanternApi,
    palette: LanternPalette,
    back: CardsBack,
    /** The library, for the Print sheet picker. */
    cards: List<LanternCard>,
    serverAdmin: Boolean,
    /** The family's "add cards" setting. */
    addCards: String?,
    /** How many cards wait for the server admin, whenever the list is read. */
    onWaiting: (Int) -> Unit,
    /** Opens a card in the app; answers an error line, or null when it opened. */
    onOpenCard: suspend (slug: String) -> String?,
    onLibraryChanged: () -> Unit,
    onSessionExpired: () -> Unit,
    /** A YouTube link shared to the app, until the YouTube page has it. */
    youtubeShare: String? = null,
    onYoutubeShareTaken: () -> Unit = {},
    /** A draft to open the card maker on (a duplicated card), until it has been. */
    openDraft: DraftStart? = null,
    onDraftOpened: () -> Unit = {},
) {
    var pageName by rememberSaveable { mutableStateOf(CardsPage.START.name) }
    val page = allowedCardsPage(CardsPage.valueOf(pageName), serverAdmin)
    val approvalNote = ADD_CARDS_ASK_NOTE.takeIf { needsApproval(serverAdmin, addCards) }
    // An existing draft the Create page opens on (a free-source import), kept across a turn of the phone.
    var startDraft by rememberSaveable(stateSaver = DraftStartSaver) { mutableStateOf<DraftStart?>(null) }
    // Reported by the Create page: audio or details would be lost by leaving.
    var createHasWork by remember { mutableStateOf(false) }
    var askLeaveCreate by remember { mutableStateOf(false) }
    // Bumped to throw the Create page away (after a card is made, or when it is discarded).
    var createKey by rememberSaveable { mutableIntStateOf(0) }
    // Files picked on the start page, for the card page to upload.
    var startFiles by remember { mutableStateOf<List<PickedAudio>>(emptyList()) }
    val context = LocalContext.current
    val filesPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            startFiles = uris.map { pickedAudio(context, it) }
            startDraft = null
            createKey++
            pageName = CardsPage.CREATE.name
        }
    }

    val goStart = { pageName = CardsPage.START.name; createHasWork = false }
    val reviewDraft = { d: DraftStart ->
        startDraft = d
        createKey++
        createHasWork = false
        pageName = CardsPage.CREATE.name
    }
    LaunchedEffect(openDraft) {
        if (openDraft != null) {
            reviewDraft(openDraft)
            onDraftOpened()
        }
    }
    SideEffect {
        back.handler = {
            when {
                page == CardsPage.START -> false
                page == CardsPage.CREATE && createHasWork -> { askLeaveCreate = true; true }
                else -> { goStart(); true }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { back.handler = null } }
    LaunchedEffect(youtubeShare) {
        if (youtubeShare == null) return@LaunchedEffect
        // A card being made is never thrown away for a shared link.
        if (page == CardsPage.CREATE && createHasWork) {
            Toast.makeText(context, "Finish this card first, then share again.", Toast.LENGTH_LONG).show()
            onYoutubeShareTaken()
        } else pageName = CardsPage.YOUTUBE.name
    }

    when (page) {
        CardsPage.START -> CardsStart(
            api, palette, serverAdmin, approvalNote,
            onOpen = { if (it == CardsPage.CREATE) filesPicker.launch(AUDIO_PICK_TYPES) else pageName = it.name },
            onReview = reviewDraft, onOpenCard = onOpenCard, onWaiting = onWaiting,
            onLibraryChanged = onLibraryChanged, onSessionExpired = onSessionExpired,
        )
        CardsPage.CREATE -> key(createKey) {
            CreateCardPage(
                api, palette, back,
                start = startDraft,
                files = startFiles,
                onFilesTaken = { startFiles = emptyList() },
                serverAdmin = serverAdmin,
                suggestions = serverAdmin,
                approvalNote = approvalNote,
                askLeave = askLeaveCreate,
                onAskLeaveDone = { askLeaveCreate = false },
                onWork = { createHasWork = it },
                onLeave = goStart,
                onReset = { startDraft = null; createKey++; createHasWork = false },
                onOpenCard = onOpenCard,
                onLibraryChanged = onLibraryChanged,
                onSessionExpired = onSessionExpired,
            )
        }
        CardsPage.IMPORT -> AbsImportPage(api, palette, onOpenCard = onOpenCard, onLibraryChanged = onLibraryChanged, onSessionExpired = onSessionExpired)
        CardsPage.SOURCES -> SourcesPage(api, palette, onReview = reviewDraft, onSessionExpired = onSessionExpired)
        CardsPage.PODCASTS -> PodcastsPage(api, palette, back, onReview = reviewDraft, onSessionExpired = onSessionExpired)
        CardsPage.YOUTUBE -> YoutubePage(api, palette, back, youtubeShare, onYoutubeShareTaken, onReview = reviewDraft, onSessionExpired = onSessionExpired)
        CardsPage.PRINT -> PrintPage(api, palette, cards, onSessionExpired = onSessionExpired)
        CardsPage.REVIEW -> WaitingCardsPage(api, palette, onWaiting = onWaiting, onLibraryChanged = onLibraryChanged, onSessionExpired = onSessionExpired)
    }
}

@Composable
private fun CardsStart(
    api: LanternApi,
    palette: LanternPalette,
    serverAdmin: Boolean,
    approvalNote: String?,
    onOpen: (CardsPage) -> Unit,
    onReview: (DraftStart) -> Unit,
    onOpenCard: suspend (String) -> String?,
    onWaiting: (Int) -> Unit,
    onLibraryChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    // Bumped when a job ends, so the lists below show what it left.
    var ended by remember { mutableIntStateOf(0) }
    // Unfinished cards already offered under "In progress".
    var stripDrafts by remember { mutableStateOf<Set<String>>(emptySet()) }
    // The YouTube row is there only when the server has the helper set up.
    var youtube by remember { mutableStateOf(false) }
    if (serverAdmin) LaunchedEffect(Unit) { api.youtubeStatus().onSuccess { youtube = it.configured } }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "cards-jobs") { JobsStrip(api, palette, onReview, { stripDrafts = it }, { ended++; onLibraryChanged() }, onSessionExpired) }
        if (serverAdmin) item(key = "cards-waiting") { WaitingCardsEntry(api, palette, onWaiting, onSessionExpired) { onOpen(CardsPage.REVIEW) } }
        item(key = "cards-drafts") { UnfinishedCards(api, palette, ended, stripDrafts, onReview, onSessionExpired) }
        item(key = "cards-new") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GroupHeading("New card from", palette)
                if (approvalNote != null) Text(approvalNote, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                ActionGroup(palette, newCardRows(serverAdmin, youtube).map { row ->
                    @Composable {
                        val icon = when (row.page) {
                            CardsPage.SOURCES -> Icons.AutoMirrored.Outlined.MenuBook
                            CardsPage.PODCASTS -> Icons.Outlined.Podcasts
                            CardsPage.YOUTUBE -> Icons.Outlined.SmartDisplay
                            CardsPage.IMPORT -> Icons.Outlined.LibraryBooks
                            else -> Icons.Outlined.AudioFile
                        }
                        ActionRow(row.title, icon, palette, hint = row.hint, trailing = { RowChevron(palette) }) { onOpen(row.page) }
                    }
                })
                if (!serverAdmin) EmptyNote(ORIGINAL_CARD_HOW, palette)
            }
        }
        if (serverAdmin) item(key = "cards-more") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GroupHeading("More", palette)
                ActionGroup(palette, listOf(
                    { ActionRow("Print card covers", Icons.Outlined.Print, palette, hint = "A sheet to cut out", trailing = { RowChevron(palette) }) { onOpen(CardsPage.PRINT) } },
                    { ArchiveUpload(api, palette, onLibraryChanged) },
                ))
            }
        }
        else item(key = "cards-sent") { SentCards(api, palette, ended, onOpenCard, onLibraryChanged, onSessionExpired) }
    }
}

/** The mark of a row that opens another page. */
@Composable
internal fun RowChevron(palette: LanternPalette) {
    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
}

/** The jobs in progress or needing a look, kept fresh while the screen is open: quickly while one runs, now and then otherwise. */
@Composable
private fun JobsStrip(
    api: LanternApi,
    palette: LanternPalette,
    onReview: (DraftStart) -> Unit,
    onDrafts: (Set<String>) -> Unit,
    onLibraryChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var jobs by remember { mutableStateOf<List<ImportJob>?>(null) }
    var problem by remember { mutableStateOf("") }
    // A finished job's results (its card, its error) come from its own route; asked for once, or until its draft is gone.
    var details by remember { mutableStateOf<Map<String, ImportJob>>(emptyMap()) }
    val prefs = LocalContext.current.getSharedPreferences("lantern_prefs", android.content.Context.MODE_PRIVATE)
    // Notices that were dismissed stay hidden, also after the app restarts.
    var dismissed by remember { mutableStateOf(prefs.getStringSet(DISMISSED_JOBS_KEY, emptySet()).orEmpty().toSet()) }
    var reload by remember { mutableIntStateOf(0) }
    val libraryChanged by rememberUpdatedState(onLibraryChanged)

    LaunchedEffect(reload) {
        var seenRunning = emptySet<String>()
        while (true) {
            api.fetchAbsJobs().fold(
                onSuccess = { list ->
                    jobs = list
                    problem = ""
                    val running = list.filter { isRunning(it) }.map { it.id }.toSet()
                    // A job that was running a moment ago has ended: the library may have new cards.
                    if ((seenRunning - running).isNotEmpty()) libraryChanged()
                    seenRunning = running
                    val wanted = list.filter { mayNeedAttention(it) && it.id !in dismissed && details[it.id].let { d -> d == null || sourceDraft(d) != null } }
                    if (wanted.isNotEmpty()) {
                        val got = wanted.mapNotNull { j -> api.fetchAbsJob(j.id).getOrNull() }
                        if (got.isNotEmpty()) details = details + got.associateBy { it.id }
                    }
                },
                onFailure = { problem = failText(it, "Couldn't load the jobs", onSessionExpired) },
            )
            delay(if (jobs.orEmpty().any { isRunning(it) }) 1500 else 8000)
        }
    }

    val list = jobs.orEmpty().map { if (isRunning(it)) it else details[it.id]?.let { full -> full.copy(counts = it.counts) } ?: it }
    val shown = stripJobs(list, dismissed)
    val drafts = shown.mapNotNull { sourceDraft(it)?.draftId }.toSet()
    LaunchedEffect(drafts) { onDrafts(drafts) }
    if (shown.isEmpty() && problem.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("In progress", palette)
        ErrorText(problem, palette)
        shown.forEach { job ->
            key(job.id) {
                JobRow(api, palette, job, onReview, onChanged = { reload++ }, onDismiss = {
                    dismissed = (dismissed + job.id).toList().takeLast(DISMISSED_JOBS_KEPT).toSet()
                    prefs.edit().putStringSet(DISMISSED_JOBS_KEY, dismissed).apply()
                }, onSessionExpired = onSessionExpired)
            }
        }
    }
}

private const val DISMISSED_JOBS_KEY = "cards_dismissed_jobs"
private const val DISMISSED_JOBS_KEPT = 200

@Composable
private fun JobRow(
    api: LanternApi,
    palette: LanternPalette,
    job: ImportJob,
    onReview: (DraftStart) -> Unit,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    val running = isRunning(job)
    val failed = jobFailed(job)
    val draft = sourceDraft(job)
    val retry = !running && (canRetryAll(job) || (draft != null && jobFailedFiles(job).isNotEmpty()))
    // A cancel asked for here has landed.
    LaunchedEffect(job.status) { busy = false }

    Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(jobTitle(job), color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 2)
            Text(jobKindLabel(job), color = palette.accentInk, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.clip(RoundedCornerShape(50)).background(palette.alt).padding(horizontal = 10.dp, vertical = 3.dp))
        }
        if (running) LinearProgressIndicator(progress = { percent(job.done, job.total) / 100f }, modifier = Modifier.fillMaxWidth(), color = palette.accentFill, trackColor = palette.alt)
        Text(jobEndLine(job), color = if (failed) palette.dangerInk else palette.muted, fontSize = 13.sp)
        if (running) job.note?.let { Text(it, color = palette.muted, fontSize = 13.sp) }
        ErrorText(problem, palette)
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (running) AbsTonalButton(if (busy) "Stopping…" else "Cancel", palette, enabled = !busy) {
                busy = true
                problem = ""
                scope.launch {
                    api.cancelAbsJob(job.id).fold(
                        onSuccess = { onChanged() },
                        onFailure = { problem = failText(it, "Couldn't stop it", onSessionExpired); busy = false },
                    )
                }
            }
            if (draft != null) AbsButton("Review and make", palette) { onReview(draft) }
            if (retry) AbsTonalButton(if (draft != null) "Try those again" else "Try again", palette, enabled = !busy) {
                busy = true
                problem = ""
                scope.launch {
                    api.retrySourceJob(job.id).fold(
                        // The new job takes this one's place.
                        onSuccess = { onDismiss(); onChanged() },
                        onFailure = { problem = failText(it, "Couldn't try again", onSessionExpired); busy = false },
                    )
                }
            }
            if (!running) TextButton(onClick = onDismiss) { Text("Dismiss", color = palette.muted) }
        }
    }
}

/** Keeps the draft the Create page opens on through a turn of the phone. */
private val DraftStartSaver: Saver<DraftStart?, Any> = listSaver(
    save = { d -> if (d == null) emptyList() else listOf(d.draftId, d.prefill.title, d.prefill.author, d.prefill.description, d.prefill.language, d.prefill.coverUrl.orEmpty(), if (d.prefill.autoIcons) "1" else "") },
    restore = { l -> if (l.isEmpty()) null else DraftStart(l[0], DraftPrefill(l[1], l[2], l[3], l[4], l[5].ifEmpty { null }, l[6] == "1")) },
)
