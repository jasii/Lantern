package app.lantern.player

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

/** Card files (.7z) made elsewhere or exported from Lantern: a row under "More" (web `ArchiveUpload`). */
@Composable
internal fun ArchiveUpload(api: LanternApi, palette: LanternPalette, onLibraryChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy = true
        lines = listOf("Uploading ${countText(uris.size, "file")}...")
        scope.launch {
            api.uploadArchives(context, uris).fold(
                onSuccess = { lines = it; onLibraryChanged() },
                onFailure = { lines = listOf("Upload failed. ${friendlyError(it)}") },
            )
            busy = false
        }
    }
    ActionRow(
        "Finished card files", Icons.Outlined.FolderZip, palette,
        hint = lines.joinToString("\n").ifEmpty { "Add .7z files made by Lantern" }, enabled = !busy,
    ) { picker.launch(arrayOf("*/*")) }
}
