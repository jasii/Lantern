package app.lantern.player

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream

/** How much of a download is done, 0 to 100; 0 while the size is unknown. */
fun downloadPercent(done: Long, total: Long): Int = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)

/** Copies everything and reports the percentage each time it changes, starting with 0. */
fun copyWithProgress(from: InputStream, to: OutputStream, total: Long, onPercent: (Int) -> Unit) {
    val buffer = ByteArray(64 * 1024)
    var done = 0L
    var shown = 0
    onPercent(shown)
    while (true) {
        val read = from.read(buffer)
        if (read < 0) return
        to.write(buffer, 0, read)
        done += read
        val percent = downloadPercent(done, total)
        if (percent != shown) {
            shown = percent
            onPercent(percent)
        }
    }
}

/** Self-update from the APKs attached to GitHub releases. */
object Updater {
    private const val LATEST = "https://api.github.com/repos/jasii/lantern/releases/latest"
    private val client = OkHttpClient()

    data class Release(val version: String, val apkUrl: String)

    fun installedVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    private fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(".").map { it.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff > 0
        }
        return false
    }

    /** The newer release, or null when up to date. Fails when GitHub can't be asked. */
    suspend fun check(context: Context): Result<Release?> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(Request.Builder().url(LATEST).build()).execute().use { res ->
                check(res.isSuccessful) { "GitHub answered ${res.code}" }
                val json = JSONObject(res.body!!.string())
                val version = json.getString("tag_name").removePrefix("v")
                if (!isNewer(version, installedVersion(context))) return@use null
                val assets = json.getJSONArray("assets")
                (0 until assets.length())
                    .map { assets.getJSONObject(it) }
                    .firstOrNull { it.getString("name").endsWith(".apk") }
                    ?.let { Release(version, it.getString("browser_download_url")) }
            }
        }
    }

    /**
     * Android verifies the APK is signed with the same key as the installed app.
     * [onPercent] gets the download's progress, on a background thread.
     */
    suspend fun install(context: Context, release: Release, onPercent: (Int) -> Unit): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                client.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { res ->
                    check(res.isSuccessful) { "Download failed (${res.code})" }
                    val body = res.body!!
                    session.openWrite("update.apk", 0, body.contentLength()).use { out ->
                        copyWithProgress(body.byteStream(), out, body.contentLength(), onPercent)
                        session.fsync(out)
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val status = PendingIntent.getBroadcast(
                    context, sessionId, Intent(context, UpdateReceiver::class.java), flags,
                )
                session.commit(status.intentSender)
            }
        }
    }
}

/**
 * State behind a "Check for updates" row: [run] checks first, then installs what it found.
 * [percent] is the download's progress, null when nothing is downloading.
 */
class UpdateCheck(val status: String, val percent: Int?, val run: () -> Unit)

@Composable
fun rememberUpdateCheck(): UpdateCheck {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var release by remember { mutableStateOf<Updater.Release?>(null) }
    var busy by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf<Int?>(null) }

    return UpdateCheck(percent?.let { "$status $it%" } ?: status, percent) {
        if (!busy) {
            busy = true
            val found = release
            scope.launch {
                if (found == null) {
                    status = "Checking..."
                    Updater.check(context)
                        .onSuccess {
                            release = it
                            status = if (it == null) "You're up to date" else "Press to install ${it.version}"
                        }
                        .onFailure { status = "Couldn't check for updates. ${friendlyError(it)}" }
                } else {
                    status = "Downloading ${found.version}..."
                    percent = 0
                    val installed = Updater.install(context, found) { percent = it }
                    percent = null
                    installed
                        // Android may stop to ask for permission; pressing again then finishes the job.
                        .onSuccess { status = "Installing ${found.version}. Press again if nothing happens" }
                        .onFailure { status = "Update failed. ${friendlyError(it)}" }
                }
                busy = false
            }
        }
    }
}

/** The bar under a "Check for updates" row while the update downloads. */
@Composable
fun UpdateProgress(percent: Int, palette: LanternPalette) =
    LinearProgressIndicator(
        progress = { percent / 100f },
        modifier = Modifier.fillMaxWidth(),
        color = palette.accentFill,
        trackColor = palette.alt,
    )

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> Toast.makeText(
                context,
                "Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}

private const val MINUTE_MS = 60_000L
private const val UPDATE_CHECK_MS = 6 * 60 * MINUTE_MS

/** Offers a new release when the app opens, at most every [UPDATE_CHECK_MS]. */
@Composable
fun UpdatePrompt(enabled: Boolean) {
    WhatsNewDialog(enabled)

    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<Updater.Release?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var percent by remember { mutableStateOf<Int?>(null) }

    // Saved, so "Later" also holds through a rotation.
    var nextCheckAt by rememberSaveable { mutableLongStateOf(0L) }
    fun close(quietMs: Long) {
        release = null
        status = null
        nextCheckAt = System.currentTimeMillis() + quietMs
    }

    WhileOpen(enabled, everyMs = 15 * MINUTE_MS) {
        if (enabled && release == null && System.currentTimeMillis() >= nextCheckAt) {
            Updater.check(context).onSuccess { if (it == null) close(UPDATE_CHECK_MS) else release = it }
        }
    }

    val update = release ?: return
    if (!enabled) return
    AlertDialog(
        onDismissRequest = { close(UPDATE_CHECK_MS) },
        title = { Text("Update available") },
        text = {
            val done = percent
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (done != null) "Downloading... $done%" else status ?: "Version ${update.version} is ready to install.")
                if (done != null) LinearProgressIndicator(progress = { done / 100f }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(
                enabled = percent == null,
                onClick = {
                    percent = 0
                    scope.launch {
                        val installed = Updater.install(context, update) { percent = it }
                        percent = null
                        installed
                            // Android asks to confirm next; offer again soon if that was cancelled.
                            .onSuccess { close(10 * MINUTE_MS) }
                            .onFailure { status = "Update failed. ${friendlyError(it)}" }
                    }
                },
            ) { Text("Update") }
        },
        dismissButton = { TextButton(onClick = { close(UPDATE_CHECK_MS) }) { Text("Later") } },
    )
}
