package app.lantern.player

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Server admin dialog: pick how to export an Audiobookshelf card, watch it work, then save the card file
 * where the person chooses (the web `ExportDialog`).
 */
@Composable
fun ExportDialog(
    slug: String,
    api: LanternApi,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf("tracks") }
    var job by remember { mutableStateOf<ExportJob?>(null) }
    var starting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    // The job being watched; changing it restarts the polling.
    var watching by remember { mutableStateOf<String?>(null) }

    // Closing the dialog leaves a running export going: pick it (or its finished file) up again.
    LaunchedEffect(slug) {
        api.fetchLatestExport(slug).onSuccess { latest ->
            val action = resumeState(latest)
            if (latest != null && action != "fresh") {
                if (job == null) job = latest
                if (action == "watch") watching = latest.jobId
            }
        }
    }

    LaunchedEffect(watching) {
        val id = watching ?: return@LaunchedEffect
        watchJob(
            fetch = { api.fetchExportJob(id) },
            onJob = { job = it },
            onLost = { error = failText(it, "Couldn't check the export", onSessionExpired) },
        )
    }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-7z-compressed")) { dest ->
        val id = job?.jobId
        if (dest == null || id == null) return@rememberLauncherForActivityResult
        scope.launch {
            saving = true; error = ""
            api.downloadExport(context, id, dest)
                .onSuccess { saved = true }
                .onFailure { error = failText(it, "The download failed", onSessionExpired) }
            saving = false
        }
    }

    fun start() {
        scope.launch {
            starting = true; error = ""
            api.startExport(slug, mode)
                .onSuccess { id -> job = ExportJob(id, "queued"); watching = id }
                .onFailure { e ->
                    // Already running (closed and reopened, or started elsewhere): carry on with that one.
                    val resumed = if (isAlreadyRunning(e.message)) api.fetchLatestExport(slug).getOrNull() else null
                    if (resumed != null && resumeState(resumed) != "fresh") { job = resumed; watching = resumed.jobId }
                    else error = failText(e, "Couldn't start the export", onSessionExpired)
                }
            starting = false
        }
    }

    fun cancel() {
        val id = job?.jobId ?: return
        scope.launch {
            error = ""
            api.cancelExport(id).onFailure { error = failText(it, "Couldn't cancel the export", onSessionExpired) }
        }
    }

    val current = job
    val active = current != null && !isFinished(current.status)

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Export as card file", fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (current == null) {
                    ChoiceList(EXPORT_MODES, mode, !starting, palette) { mode = it }
                } else {
                    JobProgress(current, jobMessage(current), palette)
                    if (saved) Text("Saved.", color = palette.okInk, fontSize = 14.sp)
                }
                if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (current == null) {
                    Button(enabled = !starting, onClick = { start() }) { Text(if (starting) "Starting…" else "Start") }
                }
                if (active) TextButton(onClick = { cancel() }) { Text("Cancel export") }
                if (current?.status == "done") {
                    Button(enabled = !saving, onClick = { saved = false; saver.launch(current.fileName.ifBlank { "card.7z" }) }) {
                        Text(if (saving) "Saving…" else "Save ${fileLabel(current)}".trim())
                    }
                }
                if (current != null && isFinished(current.status)) {
                    TextButton(onClick = { job = null; watching = null; error = ""; saved = false }) {
                        Text(if (current.status == "done") "Export a different version" else "Try again")
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(if (active) "Hide" else "Close") } },
    )
}

/** Asks about a job every [EXPORT_POLL_MS] until it is finished; [onLost] after more than three failures in a row. */
internal suspend fun watchJob(fetch: suspend () -> Result<ExportJob>, onJob: (ExportJob) -> Unit, onLost: (Throwable) -> Unit) {
    var failures = 0
    while (true) {
        val got = fetch()
        val next = got.getOrNull()
        if (next != null) {
            failures = 0
            onJob(next)
            if (isFinished(next.status)) break
        } else if (++failures > 3) {
            onLost(got.exceptionOrNull() ?: IllegalStateException())
            break
        }
        delay(EXPORT_POLL_MS)
    }
}

/** Radio buttons with a line of help under each. */
@Composable
internal fun ChoiceList(choices: List<ExportMode>, selected: String, enabled: Boolean, palette: LanternPalette, onPick: (String) -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        choices.forEach { m ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = selected == m.mode, enabled = enabled, role = Role.RadioButton) { onPick(m.mode) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected == m.mode, onClick = null, enabled = enabled)
                Column(Modifier.padding(start = 10.dp)) {
                    Text(m.label, fontWeight = FontWeight.Bold, color = palette.ink)
                    Text(m.hint, fontSize = 13.sp, color = palette.muted)
                }
            }
        }
    }
}

/** A job's progress bar, percentage and status line, laid out by the column around it. */
@Composable
internal fun JobProgress(job: ExportJob, message: String, palette: LanternPalette) {
    val pct = if (job.status == "done") 100 else percent(job.progress)
    LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth(), color = palette.accent, trackColor = palette.alt)
    Text("$pct%", fontSize = 12.sp, color = palette.muted)
    Text(message, color = palette.ink, fontSize = 14.sp)
}
