package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

/*
 * The lists on the Cards page for parents adding cards: unfinished drafts and "Cards you sent" (the parent), and
 * "Cards waiting for you" (the server admin), who can listen before deciding.
 */

private const val WAITING_ENTRY_REFRESH_MS = 60_000L

/** A server without these routes: show nothing rather than an error. */
private fun notOnThisServer(e: Throwable) = e is ApiStatusError && (e.status == 404 || e.status == 405)

/** The family's unfinished "Create a card" drafts, to continue or discard. Nothing when there are none. */
@Composable
internal fun UnfinishedCards(
    api: LanternApi,
    palette: LanternPalette,
    ended: Int,
    /** Drafts already offered above this list. */
    elsewhere: Set<String>,
    onContinue: (DraftStart) -> Unit,
    onSessionExpired: () -> Unit,
) {
    var all by remember { mutableStateOf<List<DraftSummary>>(emptyList()) }
    var problem by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf<DraftSummary?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(reload, ended) {
        api.fetchDrafts().fold(
            onSuccess = { all = it },
            onFailure = { if (!notOnThisServer(it)) problem = failText(it, "Couldn't load your unfinished cards", onSessionExpired) },
        )
    }
    val drafts = all.filter { it.draftId !in elsewhere }
    if (drafts.isEmpty() && problem.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupHeading("Unfinished cards", palette)
        ErrorText(problem, palette)
        ActionGroup(palette, drafts.map { d ->
            @Composable {
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clickable(onClickLabel = "Continue", role = Role.Button) { onContinue(DraftStart(d.draftId)) }
                        .heightIn(min = 56.dp).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(draftTitle(d), color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(draftLine(d), color = palette.muted, fontSize = 13.sp)
                    }
                    TextButton(onClick = { discard = d }, modifier = Modifier.heightIn(min = 48.dp)) {
                        // Every row has the same button, so it reads out with the row's name.
                        Text("Discard", color = palette.dangerInk, modifier = Modifier.clearAndSetSemantics { contentDescription = "Discard ${draftTitle(d)}" })
                    }
                }
            }
        })
    }
    discard?.let { d ->
        ConfirmDialog(
            title = "Discard this card?",
            text = "The audio you added for \"${draftTitle(d)}\" is removed.",
            confirmLabel = "Discard", palette = palette, danger = true,
            onConfirm = {
                discard = null
                scope.launch {
                    problem = ""
                    api.deleteDraft(d.draftId).onFailure { problem = failText(it, "Couldn't discard the card", onSessionExpired) }
                    reload++
                }
            },
            onCancel = { discard = null },
        )
    }
}

/** What the family sent for approval, and what became of it. */
@Composable
internal fun SentCards(
    api: LanternApi,
    palette: LanternPalette,
    ended: Int,
    onOpenCard: suspend (String) -> String?,
    onLibraryChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var sent by remember { mutableStateOf<List<CardSubmission>>(emptyList()) }
    var problem by remember { mutableStateOf("") }
    var withdraw by remember { mutableStateOf<CardSubmission?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(reload, ended) {
        api.fetchSentCards().fold(
            onSuccess = { sent = it },
            onFailure = { if (!notOnThisServer(it)) problem = failText(it, "Couldn't load the cards you sent", onSessionExpired) },
        )
    }
    if (sent.isEmpty() && problem.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("Cards you sent", palette)
        ErrorText(problem, palette)
        sent.forEach { s ->
            Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(submissionTitle(s), color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                if (s.author.isNotBlank()) Text(s.author, color = palette.muted, fontSize = 13.sp)
                Text(submissionStatusText(s.status), color = palette.ink, fontSize = 14.sp)
                val reason = declineReasonLine(s)
                if (reason.isNotEmpty()) Text(reason, color = palette.muted, fontSize = 13.sp)
                val slug = s.slug
                if (s.status == "approved" && slug != null) {
                    AbsButton("Open book", palette, modifier = Modifier.heightIn(min = 48.dp)) {
                        onLibraryChanged()
                        scope.launch { problem = onOpenCard(slug).orEmpty() }
                    }
                }
                if (s.status == "waiting") {
                    AbsTonalButton("Withdraw", palette, modifier = Modifier.heightIn(min = 48.dp)) { withdraw = s }
                }
            }
        }
    }
    withdraw?.let { s ->
        ConfirmDialog(
            title = "Withdraw this card?",
            text = "\"${submissionTitle(s)}\" will not be added to the library.",
            confirmLabel = "Withdraw", palette = palette, danger = true,
            onConfirm = {
                withdraw = null
                scope.launch {
                    problem = ""
                    api.withdrawSentCard(s.id).onFailure { problem = failText(it, "Couldn't withdraw the card", onSessionExpired) }
                    reload++
                }
            },
            onCancel = { withdraw = null },
        )
    }
}

/** The way in to the waiting cards, shown to the server admin while there are any. */
@Composable
internal fun WaitingCardsEntry(
    api: LanternApi,
    palette: LanternPalette,
    onWaiting: (Int) -> Unit,
    onSessionExpired: () -> Unit,
    onOpen: () -> Unit,
) {
    var count by remember { mutableIntStateOf(0) }
    val report by rememberUpdatedState(onWaiting)
    WhileOpen(Unit, everyMs = WAITING_ENTRY_REFRESH_MS) {
        api.fetchWaitingCards().fold(
            onSuccess = { count = it.size; report(it.size) },
            onFailure = { if (it is SessionExpired) onSessionExpired() },
        )
    }
    if (count <= 0) return
    AbsButton(waitingTitle(count), palette, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = onOpen)
}

/** The server admin's list: listen, then approve or decline. */
@Composable
internal fun WaitingCardsPage(
    api: LanternApi,
    palette: LanternPalette,
    onWaiting: (Int) -> Unit,
    onLibraryChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var cards by remember { mutableStateOf<List<CardSubmission>?>(null) }
    var problem by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var deciding by remember { mutableStateOf<String?>(null) }
    var declining by remember { mutableStateOf<CardSubmission?>(null) }
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onWaiting)
    val preview = rememberPreviewPlayer()

    LaunchedEffect(reload) {
        api.fetchWaitingCards().fold(
            onSuccess = { cards = it; problem = ""; report(it.size) },
            onFailure = { problem = failText(it, "Couldn't load the waiting cards", onSessionExpired) },
        )
    }

    fun decide(s: CardSubmission, done: String, call: suspend () -> Result<Unit>, approved: Boolean) {
        preview.release()
        deciding = s.id
        message = ""
        scope.launch {
            call().fold(
                onSuccess = {
                    message = done
                    if (approved) onLibraryChanged()
                },
                // Someone else may have decided first: say what the server says and read the list again.
                onFailure = { message = failText(it, "That didn't work", onSessionExpired) },
            )
            reload++
            deciding = null
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "waiting-head") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("Cards waiting for you", palette)
                if (message.isNotEmpty()) Text(message, color = palette.ink, fontSize = 14.sp)
                if (problem.isNotEmpty()) LoadError(problem, palette) { problem = ""; reload++ }
                else if (cards == null) CircularProgressIndicator(Modifier.size(24.dp))
                else if (cards.orEmpty().isEmpty()) EmptyNote("No cards are waiting.", palette)
            }
        }
        items(cards.orEmpty(), key = { it.id }) { s ->
            WaitingCard(
                api, palette, s, preview, busy = deciding != null,
                onApprove = { decide(s, "Added \"${submissionTitle(s)}\".", { api.approveWaitingCard(s.id) }, approved = true) },
                onDecline = { preview.pause(); declining = s },
            )
        }
    }

    declining?.let { s ->
        DeclineDialog(
            palette, submissionTitle(s),
            onDecline = { reason ->
                declining = null
                decide(s, "Declined \"${submissionTitle(s)}\".", { api.declineWaitingCard(s.id, reason) }, approved = false)
            },
            onCancel = { declining = null },
        )
    }
}

@Composable
private fun WaitingCard(
    api: LanternApi,
    palette: LanternPalette,
    s: CardSubmission,
    preview: PreviewPlayer,
    busy: Boolean,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.width(72.dp).height(114.dp).clip(RoundedCornerShape(8.dp)).background(palette.alt)) {
                s.coverPath?.let {
                    AsyncImage(model = api.absUrl(it), contentDescription = "Cover of ${submissionTitle(s)}", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(submissionTitle(s), color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                if (s.author.isNotBlank()) Text(s.author, color = palette.ink, fontSize = 14.sp)
                if (senderLine(s).isNotEmpty()) Text(senderLine(s), color = palette.muted, fontSize = 13.sp)
                Text(cardLengthLine(s.tracks, s.seconds), color = palette.muted, fontSize = 13.sp)
            }
        }
        if (isShareRequest(s)) Text(SHARE_REQUEST_NOTE, color = palette.ink, fontSize = 14.sp)
        s.trackList.forEach { TrackRow(api, palette, s, it, preview) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AbsButton("Approve", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = !busy, onClick = onApprove)
            AbsTonalButton("Decline", palette, modifier = Modifier.heightIn(min = 48.dp), enabled = !busy, danger = true, onClick = onDecline)
        }
    }
}

@Composable
private fun TrackRow(
    api: LanternApi,
    palette: LanternPalette,
    s: CardSubmission,
    track: ReviewTrack,
    preview: PreviewPlayer,
) {
    val key = "${s.id}/${track.n}"
    val current = preview.key == key
    val playing = current && preview.playing
    val name = track.title.ifBlank { "Track ${track.n}" }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(
                onClick = { preview.toggle(key, api.waitingTrackUrl(s.id, track.n)) },
                modifier = Modifier.size(48.dp),
            ) {
                if (current && preview.loading) {
                    CircularProgressIndicator(Modifier.size(22.dp).semantics { contentDescription = "Loading $name" }, strokeWidth = 2.dp)
                } else {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = "${if (playing) "Pause" else "Play"} $name", tint = palette.accentInk)
                }
            }
            Text(name, color = palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
            if (track.seconds > 0) Text(playerClock((track.seconds * 1000).toLong()), color = palette.muted, fontSize = 12.sp)
        }
        if (current) PreviewPosition(preview, name, track.seconds, palette)
    }
}

@Composable
private fun DeclineDialog(palette: LanternPalette, title: String, onDecline: (String) -> Unit, onCancel: () -> Unit) {
    var reason by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Decline this card?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("\"$title\" will not be added. The family can see your reason.")
                EditField(reason, { reason = it.take(DECLINE_REASON_MAX) }, "Reason (optional)", palette, singleLine = false)
                Text("${reason.length} of $DECLINE_REASON_MAX", color = palette.muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = { onDecline(reason) }) { Text("Decline", color = palette.dangerInk) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}
