package app.lantern.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The name and size of a file the system picker returned. */
internal fun pickedAudio(context: Context, uri: Uri): PickedAudio {
    var name = ""
    var size: Long? = null
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            if (!c.isNull(0)) name = c.getString(0)
            if (!c.isNull(1)) size = c.getLong(1)
        }
    }
    return PickedAudio(uri.toString(), name.ifBlank { uri.lastPathSegment ?: "audio" }, size)
}

internal enum class UploadState { WAITING, SENDING, PROCESSING, FAILED }

internal data class UploadItem(val key: Int, val file: PickedAudio, val state: UploadState, val sent: Long = 0, val problem: String = "")

private const val PLAN_WAIT_MS = 400L

/**
 * The new card page (web `CreateCard`): the audio first, then what the card says about itself, and Make card at the
 * sticky bar. Details, the cover, each track and splitting have pages of their own. The make job is followed here,
 * with Cancel.
 */
@Composable
internal fun CreateCardPage(
    api: LanternApi,
    palette: LanternPalette,
    back: CardsBack,
    /** A draft that already holds audio (from a free source, or unfinished): its tracks and cover are loaded, the details filled in. */
    start: DraftStart?,
    /** Files picked on the start page, uploaded as the page opens. */
    files: List<PickedAudio>,
    onFilesTaken: () -> Unit,
    serverAdmin: Boolean,
    /** The category and language suggestions come from a server admin route, so only they ask for them. */
    suggestions: Boolean,
    /** Said before starting when the card has to be approved first. */
    approvalNote: String?,
    askLeave: Boolean,
    onAskLeaveDone: () -> Unit,
    onWork: (Boolean) -> Unit,
    onLeave: () -> Unit,
    onReset: () -> Unit,
    onOpenCard: suspend (String) -> String?,
    onLibraryChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = rememberSaveable(saver = CardDraftSaver) { CardDraftState() }
    val uploads: SnapshotStateMap<Int, UploadItem> = remember { mutableStateMapOf() }
    var notice by remember { mutableStateOf("") }
    var cover by remember { mutableStateOf(DraftCover(false, null)) }
    // Starts at the time, so a picture made on an earlier visit is not shown from the image cache.
    var coverVersion by remember { mutableIntStateOf((System.currentTimeMillis() / 1000).toInt()) }
    var coverProblem by remember { mutableStateOf("") }
    var coverBusy by remember { mutableStateOf(false) }
    var facets by remember { mutableStateOf(CardFacets()) }
    var problem by remember { mutableStateOf("") }
    var starting by remember { mutableStateOf(false) }
    var discarding by remember { mutableStateOf(false) }
    var separating by remember { mutableStateOf(false) }
    var draftLimit by remember { mutableStateOf("") }
    var plan by remember { mutableStateOf<DraftPlan?>(null) }
    // Where the files were cut when the plan came.
    var planCuts by remember { mutableStateOf<List<Any>>(emptyList()) }
    var naming by remember { mutableStateOf<NamingRun?>(null) }
    var namingJob by remember { mutableStateOf<Job?>(null) }
    var namingEnds by remember { mutableStateOf<Map<String, NamingNote>>(emptyMap()) }
    var planProblem by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val preview = rememberPreviewPlayer()

    val mutex = remember { Mutex() }
    val sending = remember { mutableListOf<Job>() }
    var seq by remember { mutableIntStateOf(0) }

    fun gotCover(c: DraftCover) {
        cover = c
        if (c.source == "embedded" || c.embedded) state.hasEmbeddedCover = true
    }

    LaunchedEffect(Unit) { if (suggestions) api.fetchCardFacets().onSuccess { facets = it } }
    // An existing draft: show its tracks and cover, and put what is known about it in the form.
    val opening = remember { state.draftId.ifEmpty { start?.draftId.orEmpty() }.takeIf { state.jobId == null }.orEmpty() }
    var loadingStart by remember { mutableStateOf(opening.isNotEmpty()) }
    var loadAgain by remember { mutableIntStateOf(0) }
    LaunchedEffect(loadAgain) {
        if (opening.isEmpty()) return@LaunchedEffect
        loadingStart = true
        api.fetchDraft(opening).fold(
            onSuccess = { reply ->
                state.draftId = reply.draftId
                // Only as the draft is first opened: a switch turned off since stays off.
                val first = state.tracks.isEmpty()
                if (first && (reply.prefill?.autoIcons == true || start?.prefill?.autoIcons == true)) state.autoIcons = true
                state.tracks = mergeTracks(state.tracks, reply.tracks, state.removed)
                // A copy of a card starts split, pictured and ordered as that card was.
                val copy = (reply.prefill ?: start?.prefill)?.takeIf { first && it.duplicate }
                if (copy != null) {
                    state.tracks = prefillTracks(copy, state.tracks)
                    state.order = copy.order
                }
                gotCover(reply.cover)
                state.podcast = reply.podcast
                if (state.form.title.isEmpty() && !state.titleTouched) {
                    val known = reply.prefill ?: start?.prefill
                    if (known != null) state.form = prefillForm(known, state.form)
                    state.titleTouched = state.form.title.isNotEmpty()
                }
                problem = ""
            },
            onFailure = { problem = failText(it, "Couldn't open the audio. It may have been removed after a day.", onSessionExpired) },
        )
        loadingStart = false
    }
    val uploading = uploads.values.any { it.state != UploadState.FAILED }
    // A card of one file takes that file's title until the person types one. Wait for the last upload: the first file of
    // many says nothing about the card.
    LaunchedEffect(state.tracks.size, uploading) {
        if (!uploading && !state.titleTouched && state.tracks.size == 1 && state.form.title.isEmpty()) {
            state.form = state.form.copy(title = state.tracks[0].guess.take(CARD_TITLE_MAX))
        }
    }
    val making = state.jobId != null
    val hasWork = (state.tracks.isNotEmpty() || uploads.isNotEmpty()) && !making
    LaunchedEffect(hasWork) { onWork(hasWork) }
    // Listening belongs to the page it was started on.
    LaunchedEffect(state.sub) { preview.pause() }
    SideEffect { back.inner = { !making && state.stepBack() } }
    DisposableEffect(Unit) { onDispose { back.inner = null } }

    // What the card's tracks will be, asked for whenever something is split.
    val splitAll = state.split && anyChapters(state.tracks)
    val cuts = state.tracks.map { cutOf(it, splitAll) }
    val planned = needsPlan(state.tracks, state.split)
    val planKey = if (!planned) null else listOf(
        state.split, state.autoIcons,
        // Only what changes titles, cuts or the pictures picked for the rest.
        state.order.takeIf { state.autoIcons },
        state.tracks.map { listOf(it.id, it.title, it.split, it.chapters, it.pieces, it.iconNum, it.iconId) },
    )
    LaunchedEffect(planKey) {
        planProblem = ""
        if (planKey == null || state.draftId.isEmpty()) { plan = null; return@LaunchedEffect }
        delay(PLAN_WAIT_MS)
        val request = makeRequest(state.form, state.tracks, state.split, state.normalise, state.coverChoice, plan?.tracks, state.order).copy(autoIcons = state.autoIcons)
        api.planDraft(state.draftId, request).fold(
            onSuccess = { plan = it; planCuts = cuts },
            onFailure = {
                // The last answer still fits when the cuts are the same, so what is being edited stays.
                if (planCuts != cuts) plan = null
                planProblem = failText(it, "Couldn't work out the tracks", onSessionExpired)
            },
        )
    }
    val shownPlan = plan.takeIf { planned }

    // With nothing split any more, the order shown becomes the files' own.
    LaunchedEffect(planned, state.order) {
        val order = state.order
        if (!planned && order != null && state.tracks.isNotEmpty()) {
            state.tracks = unsplitOrder(state.tracks, order)
            state.order = null
        }
    }

    fun stopNaming() {
        namingJob?.cancel()
        namingJob = null
        naming = null
    }

    fun startNaming(file: FileTracks) {
        if (naming != null) return
        val id = file.track.id
        // In the card's order, as they are read down the page.
        val pieces = arrange(toName(file.track, file.planned), state.order?.filter { it.trackId == id })
        if (pieces.isEmpty()) return
        val cut = cutOf(file.track, splitAll)
        namingEnds = namingEnds - id
        naming = NamingRun(id, cut, pieceKey(pieces[0]), 1, pieces.size)
        namingJob = scope.launch {
            val end = nameInTurn(
                pieces,
                named = { key -> !state.track(id)?.pieces?.get(key)?.title.isNullOrBlank() },
                ask = { api.nameDraftTrack(state.draftId, id, it.start, it.end) },
                onStep = { i, piece -> naming = NamingRun(id, cut, pieceKey(piece), i + 1, pieces.size) },
                write = { key, title -> state.change(id) { withPiece(it, key) { e -> e.copy(title = title) } } },
            )
            val failure = end.failure
            val text = if (failure != null) failText(failure, "Couldn't name the tracks", onSessionExpired) else unheardText(end.unheard)
            namingEnds = namingEnds + (id to NamingNote(cut, text, failure != null))
            naming = null
            namingJob = null
        }
    }

    // A run is for the split it started on.
    LaunchedEffect(cuts) {
        val run = naming
        if (run != null && run.cut !in cuts) stopNaming()
    }

    // Pictures that fit the names, asked for again when a name changes; a newer question cancels the older one.
    val names = state.tracks.map { it.id to shownTrackName(it) }
    LaunchedEffect(state.autoIcons, names, state.matchAgain) {
        state.matchProblem = false
        if (!state.autoIcons || names.isEmpty()) { state.matched = false; return@LaunchedEffect }
        delay(MATCH_WAIT_MS)
        api.matchCardIcons(names.map { it.second }).fold(
            onSuccess = { found ->
                state.matches = names.zip(found).mapNotNull { (n, icon) -> icon?.let { n.first to it } }.toMap()
                state.matched = true
            },
            onFailure = {
                if (it is SessionExpired) onSessionExpired()
                state.matches = emptyMap()
                state.matched = false
                state.matchProblem = true
            },
        )
    }

    fun patch(key: Int, change: (UploadItem) -> UploadItem) {
        uploads[key]?.let { uploads[key] = change(it) }
    }

    suspend fun send(item: UploadItem) {
        patch(item.key) { it.copy(state = UploadState.SENDING, sent = 0, problem = "") }
        var lastPct = -1
        val r = api.uploadDraftAudio(context, state.draftId, Uri.parse(item.file.uri), item.file.name, item.file.size) { sent ->
            val pct = uploadPercent(sent, item.file.size)
            if (pct != lastPct) {
                lastPct = pct
                patch(item.key) { it.copy(sent = sent, state = if (item.file.size != null && sent >= item.file.size) UploadState.PROCESSING else UploadState.SENDING) }
            }
        }
        r.fold(
            onSuccess = { reply ->
                state.draftId = reply.draftId
                state.tracks = mergeTracks(state.tracks, reply.tracks, state.removed)
                gotCover(reply.cover)
                state.podcast = reply.podcast
                uploads.remove(item.key)
            },
            onFailure = { e ->
                if (e is kotlinx.coroutines.CancellationException) return@fold
                if (e is DraftLimitReached) {
                    // Nothing was stored and no other file can start a card: say so once, with the way out.
                    draftLimit = e.message.orEmpty()
                    uploads.clear()
                    return@fold
                }
                patch(item.key) { it.copy(state = UploadState.FAILED, problem = failText(e, uploadProblem(item.file.name, 500), onSessionExpired)) }
            },
        )
    }

    fun queue(item: UploadItem) {
        sending += scope.launch { mutex.withLock { if (uploads.containsKey(item.key)) send(item) } }
    }

    fun addFiles(list: List<PickedAudio>) {
        val (accepted, skipped) = sortOutFiles(list)
        draftLimit = ""
        notice = skippedNotice(skipped)
        for (file in accepted) {
            seq += 1
            val item = UploadItem(seq, file, UploadState.WAITING)
            uploads[item.key] = item
            queue(item)
        }
    }

    LaunchedEffect(Unit) {
        if (files.isNotEmpty()) {
            addFiles(files)
            onFilesTaken()
        }
    }

    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) addFiles(uris.map { pickedAudio(context, it) })
    }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null || state.draftId.isEmpty()) return@rememberLauncherForActivityResult
        val (mime, size) = pickedInfo(context, uri)
        val bad = artProblem(mime, size)
        coverProblem = bad
        if (bad.isNotEmpty()) return@rememberLauncherForActivityResult
        coverBusy = true
        scope.launch {
            api.uploadDraftCover(context, state.draftId, uri, mime ?: "image/jpeg").fold(
                onSuccess = { cover = cover.copy(available = true, source = "upload", from = null, upload = true); state.coverChoice = CoverChoice.UPLOAD; coverVersion++ },
                onFailure = { coverProblem = failText(it, "The picture could not be saved. Try again.", onSessionExpired) },
            )
            coverBusy = false
        }
    }

    val blocker = makeBlocker(state.form.title, state.tracks.size, uploading)

    fun make() {
        if (blocker.isNotEmpty() || state.draftId.isEmpty()) return
        stopNaming()
        starting = true
        problem = ""
        scope.launch {
            val follow = state.podcast && state.follow && canFollowPodcast(state.tracks, state.split)
            api.startMake(state.draftId, makeRequest(state.form, state.tracks, state.split, state.normalise, state.coverChoice, shownPlan?.tracks, state.order).copy(followPodcast = follow, autoUpdate = follow && state.autoUpdate, autoIcons = state.autoIcons)).fold(
                onSuccess = { state.jobId = it },
                onFailure = { problem = failText(it, "Couldn't start making the card", onSessionExpired) },
            )
            starting = false
        }
    }

    fun stopUploads() {
        sending.forEach { it.cancel() }
        sending.clear()
    }

    fun discard() {
        discarding = true
        stopNaming()
        scope.launch {
            stopUploads()
            val id = state.draftId
            val r = if (id.isEmpty()) Result.success(Unit) else api.deleteDraft(id)
            r.fold(
                onSuccess = { onReset(); onLeave() },
                onFailure = { problem = failText(it, "The audio could not be removed from the server. Try again.", onSessionExpired) },
            )
            discarding = false
            onAskLeaveDone()
        }
    }

    fun separate() {
        stopNaming()
        separating = true
        problem = ""
        scope.launch {
            api.separateDraft(state.draftId, state.autoIcons).fold(
                // Each book now waits under "Unfinished cards".
                onSuccess = { onReset(); onLeave() },
                onFailure = { problem = failText(it, "Couldn't split these into separate cards", onSessionExpired) },
            )
            separating = false
        }
    }

    val current = state.jobId
    if (current != null) {
        MakingView(
            api, palette, current, state.form.title.trim(),
            onBack = { state.jobId = null; loadAgain++ },
            onAnother = onReset,
            onDone = onLeave,
            onOpenCard = onOpenCard,
            onMade = onLibraryChanged,
            onSessionExpired = onSessionExpired,
        )
        return
    }

    val sub = state.sub
    val trackId = sub.substringAfter(':', "")
    val track = state.track(trackId)
    val toCard = { state.stepBack(); Unit }
    when {
        sub == "details" -> DetailsPage(state, facets, palette, toCard)
        sub == "cover" -> CoverPage(
            api, state, cover, coverVersion, coverBusy, coverProblem, palette,
            onUpload = { coverPicker.launch("image/*") }, onBack = toCard,
            ai = if (serverAdmin) LocalAiTools.current.of(AiFeature.PICTURES) else Ai(AiState.NONE), onSessionExpired = onSessionExpired,
            onAiCover = { cover = it; state.coverChoice = CoverChoice.AI; coverVersion++ },
        )
        sub.startsWith("track:") && track != null -> {
            val files = fileTracks(state.tracks, splitAll, shownPlan?.tracks)
            val file = files.first { it.track.id == track.id }
            val order = state.order.takeIf { planned }
            TrackPage(
                api, state, track, cards = cardTracks(files, order), isFile = file.count > 1,
                planned = file.planned.singleOrNull(), preview = preview, palette = palette, onSessionExpired = onSessionExpired, onBack = toCard,
            )
        }
        sub.startsWith("split:") && track != null -> SplitPage(api, state, track, preview, palette, onSessionExpired, toCard)
        else -> CardMainPage(
            api = api,
            state = state,
            palette = palette,
            listState = listState,
            approvalNote = approvalNote,
            serverAdmin = serverAdmin,
            cover = cover,
            coverVersion = coverVersion,
            uploads = uploads.values.sortedBy { it.key },
            notice = notice,
            draftLimit = draftLimit,
            loading = loadingStart,
            loadFailed = opening.isNotEmpty() && state.tracks.isEmpty() && problem.isNotEmpty(),
            onLoadAgain = { loadAgain++ },
            plan = shownPlan,
            naming = naming,
            namingEnds = namingEnds,
            onName = { startNaming(it) },
            onStopNaming = { stopNaming() },
            onSessionExpired = onSessionExpired,
            problem = problem.ifEmpty { planProblem },
            blocker = blocker,
            starting = starting,
            separating = separating,
            onAdd = { audioPicker.launch(AUDIO_PICK_TYPES) },
            onRetry = { u -> val again = u.copy(state = UploadState.WAITING, problem = ""); uploads[u.key] = again; queue(again) },
            onDismiss = { uploads.remove(it.key) },
            onSeparate = { separate() },
            onMake = { make() },
            onBack = { back.handle() },
            onSeeUnfinished = onLeave,
        )
    }

    if (askLeave) {
        AlertDialog(
            onDismissRequest = { if (!discarding) onAskLeaveDone() },
            title = { Text("Leave this card?") },
            text = {
                Text(
                    if (state.draftId.isEmpty()) "Nothing has been uploaded yet."
                    else "Kept audio waits under Unfinished cards for a day. What you typed is not kept.",
                )
            },
            confirmButton = {
                LeaveChoices(
                    palette, discarding, canKeep = state.draftId.isNotEmpty(),
                    onKeep = { stopUploads(); stopNaming(); onAskLeaveDone(); onReset(); onLeave() },
                    onDiscard = { discard() },
                    onCancel = onAskLeaveDone,
                )
            },
        )
    }
}
