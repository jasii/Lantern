package app.lantern.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The make job: progress and Cancel, then Card ready (or what went wrong). */
@Composable
internal fun MakingView(
    api: LanternApi,
    palette: LanternPalette,
    jobId: String,
    title: String,
    onBack: () -> Unit,
    onAnother: () -> Unit,
    onDone: () -> Unit,
    onOpenCard: suspend (String) -> String?,
    onMade: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var job by remember(jobId) { mutableStateOf<ImportJob?>(null) }
    var problem by remember(jobId) { mutableStateOf("") }
    var note by remember(jobId) { mutableStateOf("") }
    var busy by remember(jobId) { mutableStateOf(false) }
    val madeCallback by rememberUpdatedState(onMade)

    // Asks every second while it runs, and once more when it ends.
    LaunchedEffect(jobId) {
        while (true) {
            api.fetchAbsJob(jobId).fold(
                onSuccess = { job = it; problem = "" },
                onFailure = { problem = failText(it, "Couldn't check on the card", onSessionExpired) },
            )
            if (job?.let { !isRunning(it) } == true) break
            delay(1000)
        }
    }
    val j = job
    val running = j == null || isRunning(j)
    val slug = j?.let { openableSlug(it) }.orEmpty()
    val made = slug.isNotEmpty()
    val sent = j != null && jobWaiting(j)
    LaunchedEffect(made) { if (made) madeCallback() }

    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "making") {
            Column(modifier = Modifier.absBox(palette), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionTitle(if (made) "Card ready" else if (sent) SENT_FOR_APPROVAL else if (running) "Making your card" else "Your card", palette)
                ErrorText(problem.ifEmpty { note }, palette)
                if (running) {
                    Text(title.ifEmpty { "Your card" }, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                    LinearProgressIndicator(progress = { (j?.let { percent(it) } ?: 0) / 100f }, modifier = Modifier.fillMaxWidth(), color = palette.accentFill, trackColor = palette.alt)
                    Text(j?.let { jobStatusText(it) } ?: "Getting ready", color = palette.ink, fontSize = 14.sp)
                    EmptyNote("You can leave this page. The card keeps being made and shows under Cards.", palette)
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
                } else if (j != null && made) {
                    Text(j.results.firstOrNull()?.title.orEmpty().ifEmpty { title }, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                    Text("The card is in your library and shared like any new card.", color = palette.ink, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AbsButton("Open card", palette) { scope.launch { onOpenCard(slug)?.let { note = it } } }
                        AbsTonalButton("Make another", palette, onClick = onAnother)
                    }
                } else if (sent) {
                    Text(title.ifEmpty { "Your card" }, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                    Text(SENT_FOR_APPROVAL_NOTE, color = palette.ink, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AbsButton("Done", palette, onClick = onDone)
                        AbsTonalButton("Make another", palette, onClick = onAnother)
                    }
                } else if (j != null) {
                    Text(if (j.status == "done") "The card could not be made" else "Stopped", color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                    Text(jobProblem(j).ifEmpty { jobStatusText(j) }, color = if (j.status == "done") palette.dangerInk else palette.ink, fontSize = 14.sp)
                    EmptyNote("Your audio and details are still here.", palette)
                    AbsButton("Back to the card", palette, onClick = onBack)
                }
            }
        }
    }
}
