package app.lantern.player

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** One version's section of assets/whats_new.md. */
private data class Notes(val version: String, val bullets: List<String>)

private const val SEEN_KEY = "whats_new_seen"
private const val MAX_VERSIONS = 3

private fun versionCode(version: String) =
    version.split(".").fold(0) { acc, part -> acc * 100 + (part.toIntOrNull() ?: 0) }

private fun readNotes(context: Context): List<Notes> {
    val text = context.assets.open("whats_new.md").bufferedReader().use { it.readText() }
    return text.split("## ").drop(1).map { section ->
        val lines = section.lines()
        Notes(lines.first().trim(), lines.filter { it.startsWith("- ") }.map { it.removePrefix("- ").trim() })
    }
}

/** The sections added since the person last looked, newest first. Empty on a fresh install. */
private fun unseenNotes(context: Context): List<Notes> {
    val prefs = context.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE)
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    val installed = versionCode(info.versionName.orEmpty())
    val seen = prefs.getString(SEEN_KEY, null)?.let(::versionCode)
    if (seen == null && info.firstInstallTime == info.lastUpdateTime) {
        prefs.edit().putString(SEEN_KEY, info.versionName).apply()
        return emptyList()
    }
    // Updating from a build without this window: show just the version now installed.
    val after = seen ?: (installed - 1)
    return runCatching { readNotes(context) }.getOrDefault(emptyList())
        .filter { versionCode(it.version) in (after + 1)..installed }
        .take(MAX_VERSIONS)
}

/** Lists what changed, once, the first time the app opens after an update. */
@Composable
fun WhatsNewDialog(enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    var notes by remember { mutableStateOf(unseenNotes(context)) }
    if (!enabled || notes.isEmpty()) return

    fun close() {
        context.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE).edit()
            .putString(SEEN_KEY, Updater.installedVersion(context)).apply()
        notes = emptyList()
    }

    // A TV remote needs something focused to press.
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text("What's new") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                notes.forEach { section ->
                    Text("Version ${section.version}", fontWeight = FontWeight.Bold)
                    section.bullets.forEach { Text("• $it") }
                }
            }
        },
        confirmButton = {
            Button(onClick = ::close, modifier = Modifier.focusRequester(focus)) { Text("OK") }
            LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        },
    )
}
