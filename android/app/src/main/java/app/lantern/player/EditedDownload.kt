package app.lantern.player

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Outlives the dialog, so that closing it can still cancel the job on the server. */
private val editedCopyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * "Download .7z" for a card with edits: the original file ([onOriginal]), or a copy with the edits, which is made on
 * the server and then saved where the person chooses (the web download dialog).
 */
@Composable
fun EditedDownloadDialog(
    slug: String,
    api: LanternApi,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onOriginal: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var choice by remember { mutableStateOf("edited") }
    var run by remember { mutableStateOf<EditedCopyRun?>(null) }
    var job by remember { mutableStateOf<ExportJob?>(null) }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    // The save picker has opened by itself once.
    var asked by remember { mutableStateOf(false) }

    // A finished copy is left for the server to delete: it may still be downloading.
    fun abandon() {
        if (job?.status != "done") run?.drop()
    }
    DisposableEffect(Unit) { onDispose { abandon() } }

    fun reset() {
        abandon()
        run = null; job = null; error = ""; saved = false; asked = false
    }

    LaunchedEffect(run) {
        val current = run ?: return@LaunchedEffect
        current.id().fold(
            onSuccess = { id ->
                watchJob(
                    fetch = { api.fetchEditedArchive(id) },
                    onJob = { job = it },
                    onLost = { error = failText(it, "Couldn't check on your copy", onSessionExpired) },
                )
            },
            onFailure = {
                error = failText(it, "Couldn't make your copy", onSessionExpired)
                run = null; job = null
            },
        )
    }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-7z-compressed")) { dest ->
        val id = job?.jobId
        if (dest == null || id == null) return@rememberLauncherForActivityResult
        scope.launch {
            saving = true; saved = false; error = ""
            api.downloadEditedArchive(context, id, dest)
                .onSuccess { saved = true }
                .onFailure { error = failText(it, "The download failed", onSessionExpired) }
            saving = false
        }
    }
    fun save() = saver.launch(job?.fileName.orEmpty().ifBlank { "card.7z" })

    LaunchedEffect(job?.status) {
        if (job?.status == "done" && !asked) {
            asked = true
            save()
        }
    }

    fun start() {
        error = ""
        job = ExportJob("", "queued")
        run = EditedCopyRun(editedCopyScope, { api.startEditedArchive(slug) }, { api.cancelEditedArchive(it) })
    }

    val current = job
    val working = current != null && !isFinished(current.status) && error.isEmpty()

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Download .7z", fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (current == null) {
                    ChoiceList(DOWNLOAD_CHOICES, choice, true, palette) { choice = it }
                } else {
                    JobProgress(current, copyMessage(current), palette)
                    if (current.status == "done") fileLabel(current).let { if (it.isNotEmpty()) Text(it, color = palette.muted, fontSize = 13.sp) }
                    if (saved) Text("Saved.", color = palette.okInk, fontSize = 14.sp)
                }
                if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (current == null) {
                    Button(onClick = { if (choice == "original") onOriginal() else start() }) { Text("Download") }
                } else if (current.status == "done") {
                    Button(enabled = !saving, onClick = { save() }) { Text(if (saving) "Saving…" else "Save") }
                } else if (!working) {
                    TextButton(onClick = { reset() }) { Text("Try again") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(if (working) "Cancel" else "Close") } },
    )
}
