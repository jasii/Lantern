package app.lantern.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun OriginalCardDialog(
    pending: PendingCardLink,
    palette: LanternPalette,
    api: LanternApi,
    /** The library has a new book: load it again. */
    onAdded: () -> Unit,
    onPlay: (slug: String) -> Unit,
    onClose: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var answer by remember(pending) { mutableStateOf<OriginalCardAnswer?>(null) }
    var job by remember(pending) { mutableStateOf<ImportJob?>(null) }
    var problem by remember(pending) { mutableStateOf("") }
    var note by remember(pending) { mutableStateOf("") }
    var stopping by remember(pending) { mutableStateOf(false) }
    val added by rememberUpdatedState(onAdded)
    val expired by rememberUpdatedState(onSessionExpired)

    // A tap must not start another book while this is open.
    DisposableEffect(Unit) {
        NfcTaps.linking = true
        onDispose { NfcTaps.linking = false }
    }
    LaunchedEffect(pending) {
        val link = pending.take() ?: return@LaunchedEffect
        val got = api.addOriginalCard(link)
        answer = got
        when (got) {
            OriginalCardAnswer.SignedOut -> expired()
            is OriginalCardAnswer.Exists -> added()
            is OriginalCardAnswer.Waiting, is OriginalCardAnswer.Failed -> {}
            is OriginalCardAnswer.Started -> while (true) {
                api.fetchAbsJob(got.jobId).fold(
                    onSuccess = { job = it; problem = "" },
                    onFailure = { problem = failText(it, "Couldn't check on the download", expired) },
                )
                val j = job
                if (j != null && !isRunning(j)) {
                    if (originalCardSlug(j) != null) added()
                    break
                }
                delay(1000)
            }
        }
    }

    val a = answer
    val j = job
    val running = a == null || (a is OriginalCardAnswer.Started && (j == null || isRunning(j)))
    val slug = when (a) {
        is OriginalCardAnswer.Exists -> a.slug
        else -> j?.let { originalCardSlug(it) }
    }
    val sent = j != null && jobWaiting(j)
    val title = when {
        running -> "Adding a book from a card"
        a is OriginalCardAnswer.Exists -> "Already in your library"
        slug != null -> "Book ready"
        a is OriginalCardAnswer.Waiting -> "Waiting for approval"
        sent -> SENT_FOR_APPROVAL
        else -> "Book not added"
    }
    AlertDialog(
        // Tapping outside or Back never loses sight of a running job by accident.
        onDismissRequest = { if (!running) onClose() },
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    running -> {
                        val bar = Modifier.fillMaxWidth()
                        if (j == null) {
                            LinearProgressIndicator(modifier = bar, color = palette.accentFill, trackColor = palette.alt)
                        } else {
                            LinearProgressIndicator(progress = { percent(j) / 100f }, modifier = bar, color = palette.accentFill, trackColor = palette.alt)
                        }
                        Text(j?.let { jobStatusText(it) } ?: "Getting ready")
                        ErrorText(problem.ifEmpty { note }, palette)
                    }
                    a is OriginalCardAnswer.Exists -> Text(if (a.title.isBlank()) "This book is already in your library." else "${a.title} is already in your library.")
                    a is OriginalCardAnswer.Failed -> Text(a.message, fontSize = 14.sp)
                    slug != null -> Text(j?.results?.firstOrNull()?.title.orEmpty())
                    a is OriginalCardAnswer.Waiting -> Text(CARD_ALREADY_WAITING)
                    sent -> Text(SENT_FOR_APPROVAL_NOTE)
                    j != null -> Text(jobProblem(j).ifEmpty { jobStatusText(j) })
                }
            }
        },
        confirmButton = {
            Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                val button = Modifier.heightIn(min = 48.dp)
                if (running) {
                    if (a is OriginalCardAnswer.Started) {
                        TextButton(
                            enabled = !stopping,
                            modifier = button,
                            onClick = {
                                stopping = true
                                note = ""
                                scope.launch {
                                    api.cancelAbsJob(a.jobId).fold(
                                        onSuccess = { job = it },
                                        onFailure = { note = failText(it, "Couldn't stop it", expired) },
                                    )
                                    stopping = false
                                }
                            },
                        ) { Text(if (stopping) "Stopping…" else "Cancel") }
                        TextButton(onClick = onClose, modifier = button) { Text("Keep going in the background") }
                    } else {
                        // Still asking the server: there is no job to stop or keep yet.
                        TextButton(onClick = onClose, modifier = button) { Text("Close") }
                    }
                } else {
                    if (slug != null) TextButton(onClick = { onPlay(slug) }, modifier = button) { Text("Play") }
                    TextButton(onClick = onClose, modifier = button) { Text("Close") }
                }
            }
        },
    )
}
