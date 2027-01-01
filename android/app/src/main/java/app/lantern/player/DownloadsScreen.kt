package app.lantern.player

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What the card screens need to offer "Download": the state of a book, whether this person may download it
 * (children only where the server's offline manifest allows), and the actions. Built once per activity; the
 * screens read it from [LocalDownloads] instead of passing it down every layer.
 */
class DownloadActions(
    val offline: Offline,
    private val api: LanternApi,
    private val scope: CoroutineScope,
    private val askNotifications: () -> Unit = {},
    private val toast: (String) -> Unit,
) {
    fun stateOf(slug: String): CardDownloadState = offline.stateOf(slug)

    /** Whether to show Download for a book that is not on this device yet. */
    fun available(slug: String): Boolean {
        val m = offline.manifest
        return canDownload(offline.adult, m?.mode, m?.versions?.keys, slug, m?.rules)
    }

    fun start(card: LanternCard) {
        askNotifications()
        scope.launch {
            offline.download(api, card.slug, CardMeta.of(card)).onFailure {
                toast(friendlyError(it, "Couldn't start the download"))
            }
        }
    }

    fun remove(slug: String) = offline.remove(slug)
}

val LocalDownloads = staticCompositionLocalOf<DownloadActions?> { null }

/** The label of a Download button for a book in this state; null when no button is needed. */
fun downloadLabel(state: CardDownloadState, available: Boolean): String? = when (state.status) {
    DownloadStatus.DOWNLOADED -> "Downloaded"
    DownloadStatus.DOWNLOADING -> "Downloading ${(state.fraction * 100).toInt()}%"
    DownloadStatus.QUEUED -> "Waiting to download"
    DownloadStatus.FAILED -> "Retry download"
    DownloadStatus.NONE -> if (available) "Download" else null
}

/** One line for the Downloads list: size and progress. */
fun downloadDetail(state: CardDownloadState, waitingForNetwork: Boolean, wifiOnly: Boolean): String = when (state.status) {
    DownloadStatus.DOWNLOADED -> formatBytes(state.bytes)
    DownloadStatus.DOWNLOADING -> "${(state.fraction * 100).toInt()}% · ${formatBytes(state.bytes)}"
    DownloadStatus.QUEUED -> if (waitingForNetwork) (if (wifiOnly) "Waiting for Wi-Fi" else "Waiting for a connection") else "Waiting"
    DownloadStatus.FAILED -> "Didn't finish. Open the book and try again"
    DownloadStatus.NONE -> ""
}

/** What a tap on Download does for a book in this state. */
private fun toggleDownload(dl: DownloadActions, card: LanternCard, state: CardDownloadState, context: android.content.Context) {
    when (state.status) {
        DownloadStatus.NONE, DownloadStatus.FAILED -> dl.start(card)
        // A tap on a finished or running download removes it (nothing else would stop a stuck one).
        else -> {
            dl.remove(card.slug)
            Toast.makeText(context, "Removed from this device", Toast.LENGTH_SHORT).show()
        }
    }
}

/** [DownloadButton] as one of the [QuickActions]; null when this person may not download the book. */
@Composable
fun downloadQuickAction(card: LanternCard): QuickAction? {
    val dl = LocalDownloads.current ?: return null
    val context = LocalContext.current
    val state = dl.stateOf(card.slug)
    val label = downloadLabel(state, dl.available(card.slug)) ?: return null
    val done = state.status == DownloadStatus.DOWNLOADED
    return QuickAction(
        // A tap removes a finished download, so it says so.
        label = if (done) "Remove download" else label,
        icon = if (done) Icons.Default.CheckCircle else Icons.Default.Download,
        on = done,
    ) { toggleDownload(dl, card, state, context) }
}

/**
 * Download button for a card: Download, progress, Downloaded (tap to remove) or Retry.
 * Nothing when this person may not download the book.
 */
@Composable
fun DownloadButton(card: LanternCard, modifier: Modifier = Modifier) {
    val dl = LocalDownloads.current ?: return
    val context = LocalContext.current
    val state = dl.stateOf(card.slug)
    val label = downloadLabel(state, dl.available(card.slug)) ?: return
    val onClick = { toggleDownload(dl, card, state, context) }
    val done = state.status == DownloadStatus.DOWNLOADED
    val content: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(if (done) Icons.Default.CheckCircle else Icons.Default.Download, contentDescription = null)
            Text(label, fontWeight = FontWeight.Bold)
            if (done) {
                Spacer(Modifier.width(2.dp))
                Text("· Remove")
            }
        }
    }
    if (done) OutlinedButton(onClick = onClick, modifier = modifier) { content() }
    else FilledTonalButton(onClick = onClick, modifier = modifier) { content() }
}

/** TV: the same action as [DownloadButton], as a D-pad chip. A second press on a finished download removes it. */
@Composable
fun TvDownloadChip(card: LanternCard, palette: LanternPalette) {
    val dl = LocalDownloads.current ?: return
    val state = dl.stateOf(card.slug)
    val label = downloadLabel(state, dl.available(card.slug)) ?: return
    TvActionChip(if (state.status == DownloadStatus.DOWNLOADED) "Downloaded (press to remove)" else label, palette) {
        when (state.status) {
            DownloadStatus.NONE, DownloadStatus.FAILED -> dl.start(card)
            else -> dl.remove(card.slug)
        }
    }
}

/** Reads the streaming cache size and limit off the main thread, and changes them. */
private class CacheControls(val context: android.content.Context) {
    var limitMb by mutableStateOf(DEFAULT_CACHE_MB)
    var usedBytes by mutableStateOf(0L)

    suspend fun load() {
        val (limit, used) = withContext(Dispatchers.IO) { MediaCaches.streamLimitMb(context) to MediaCaches.streamUsedBytes(context) }
        limitMb = limit
        usedBytes = used
        CachedAudio.refresh(context)
    }

    suspend fun choose(mb: Int) {
        limitMb = mb
        withContext(Dispatchers.IO) { MediaCaches.setStreamLimitMb(context, mb) }
        load()
    }

    suspend fun clear() {
        withContext(Dispatchers.IO) { MediaCaches.clearStream(context) }
        load()
    }
}

/**
 * The Downloads screen on a phone: the Wi-Fi rule, total used, each saved book (progress, remove), Remove all,
 * and for adults the streaming cache size. Opened from Settings.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DownloadsPage(palette: LanternPalette, adult: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val offline = remember { Offline.get(context) }
    val controls = remember { CacheControls(context) }
    val scope = rememberCoroutineScope()
    var confirmRemoveAll by rememberSaveable { mutableStateOf(false) }
    var confirmShelfOff by rememberSaveable { mutableStateOf(false) }
    // A child sees the setting only where the server lets them save books.
    val homeDevice = remember { LanternApi.shared(context).familyToken != null }
    val shelfAvailable = adult || childMayKeepBooks(offline.manifest?.mode)
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) {
        offline.refresh()
        controls.load()
    }
    if (confirmShelfOff) {
        AlertDialog(
            onDismissRequest = { confirmShelfOff = false },
            title = { Text("Stop keeping your shelf?") },
            text = { Text("The books saved for you can be removed from this phone, or kept. Books you saved yourself stay either way.") },
            confirmButton = { TextButton(onClick = { confirmShelfOff = false; offline.turnShelfOff(removeThem = true) }) { Text("Remove them", color = palette.dangerInk) } },
            dismissButton = { TextButton(onClick = { confirmShelfOff = false; offline.turnShelfOff(removeThem = false) }) { Text("Keep them") } },
        )
    }
    if (confirmRemoveAll) {
        ConfirmDialog(
            title = "Remove all downloads?",
            text = "Every book saved on this device is removed. You can download them again later.",
            confirmLabel = "Remove",
            palette = palette,
            danger = true,
            onCancel = { confirmRemoveAll = false },
            onConfirm = { confirmRemoveAll = false; offline.removeAll() },
        )
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "back") { TextButton(onClick = onBack) { Text("Back to Settings") } }
        item(key = "downloads_header") {
            SettingCard("Downloads", "${formatBytes(offline.downloadBytes)} on this device", palette, onClick = if (adult) ({ offline.chooseWifiOnly(!offline.wifiOnly) }) else null) {
                // The Wi-Fi rule is for the whole phone, so it is the adults' choice.
                if (adult) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Download only on Wi-Fi", color = palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    LanternSwitch(checked = offline.wifiOnly, onCheckedChange = { offline.chooseWifiOnly(it) })
                }
                if (offline.cards.isNotEmpty()) TextButton(onClick = { confirmRemoveAll = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove all downloads") }
            }
        }
        if (shelfAvailable) item(key = "keep_shelf") {
            val line = offline.shelfLine(shelfStatusMayShow(homeDevice, ProfileChoice.chosen))
            SettingCard(
                "Keep my shelf on this phone",
                if (adult) "Saves Continue listening, then Up Next, for offline listening" else "Saves your shelf for offline listening",
                palette,
                onClick = { if (offline.shelfOn) confirmShelfOff = true else offline.turnShelfOn() },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (offline.shelfOn) "On" else "Off", color = palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    LanternSwitch(checked = offline.shelfOn, onCheckedChange = { if (it) offline.turnShelfOn() else confirmShelfOff = true })
                }
                if (offline.shelfOn) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SHELF_LIMIT_CHOICES_GB.forEach { gb ->
                            LanternChip(shelfLimitLabel(gb), selected = offline.shelfGb == gb) { offline.setShelfLimit(gb) }
                        }
                    }
                    if (!line.isNullOrEmpty()) Text(line, color = palette.muted, fontSize = 13.sp)
                }
            }
        }
        if (offline.cards.isEmpty()) item(key = "empty") {
            Text("Nothing is saved on this device yet. Open a book and choose Download.", color = palette.muted, fontSize = 14.sp)
        }
        items(offline.cards, key = { "dl_${it.slug}" }) { card ->
            SettingCard(card.title, downloadDetail(card.state, offline.waitingForNetwork, offline.wifiOnly), palette) {
                if (card.state.status == DownloadStatus.DOWNLOADING) {
                    LinearProgressIndicator(progress = { card.state.fraction }, modifier = Modifier.fillMaxWidth())
                }
                TextButton(onClick = { offline.remove(card.slug) }) { Text("Remove") }
            }
        }
        if (adult) item(key = "stream_cache") {
            SettingCard("Streaming cache", "Recently played audio, ${formatBytes(controls.usedBytes)} used of ${cacheChoiceLabel(controls.limitMb)}", palette) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CACHE_SIZE_CHOICES_MB.forEach { mb ->
                        LanternChip(cacheChoiceLabel(mb), selected = controls.limitMb == mb) { scope.launch { controls.choose(mb) } }
                    }
                }
                TextButton(onClick = { scope.launch { controls.clear() } }) { Text("Clear cache") }
            }
        }
        if (adult && CachedAudio.books.isNotEmpty()) {
            item(key = "cached_title") {
                Text("In the streaming cache", color = palette.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp).semantics { heading() })
            }
            items(CachedAudio.books.values.toList(), key = { "cached_${it.slug}" }) { CachedBookCard(it, palette) }
            // The cache is shared, so it can hold books that are not in this person's library.
            val other = controls.usedBytes - CachedAudio.books.values.sumOf { it.bytes }
            if (other >= 1024L * 1024L) item(key = "cached_other") {
                Text("${formatBytes(other)} more is from books that aren't in your library, or were only briefly played.", color = palette.muted, fontSize = 13.sp)
            }
        }
    }
}

/** A cached book; a tap shows which of its tracks are cached. */
@Composable
private fun CachedBookCard(book: CachedBook, palette: LanternPalette) {
    var open by rememberSaveable(book.slug) { mutableStateOf(false) }
    val expandable = book.trackCount > 1
    SettingCard(
        book.title,
        cachedBookDetail(book),
        palette,
        onClick = if (expandable) ({ open = !open }) else null,
        role = if (expandable) Role.Button else null,
    ) {
        if (open) book.tracks.forEach { track ->
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${track.num}. ${track.title}", color = palette.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(cachedTrackLabel(track), color = palette.muted, fontSize = 13.sp)
            }
        }
        if (expandable) {
            Text(
                if (open) "Hide tracks" else "Show tracks",
                color = palette.accentInk,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** The Downloads screen on TV, all D-pad rows; removing asks for a second press. */
@Composable
fun TvDownloadsPage(palette: LanternPalette, adult: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val offline = remember { Offline.get(context) }
    val controls = remember { CacheControls(context) }
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) {
        offline.refresh()
        controls.load()
        runCatching { first.requestFocus() }
    }
    LazyColumn(modifier = Modifier.width(620.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "back") { SettingRow("Back to Settings", "", palette, Modifier.focusRequester(first), onClick = onBack) }
        item(key = "downloads_total") {
            SettingRow("Downloads", "${formatBytes(offline.downloadBytes)} on this device", palette) {}
        }
        item(key = "wifi_only") {
            SettingRow("Download only on Wi-Fi", if (offline.wifiOnly) "On" else "Off", palette) { offline.chooseWifiOnly(!offline.wifiOnly) }
        }
        if (offline.cards.isNotEmpty()) item(key = "downloads_remove_all") {
            var confirm by remember { mutableStateOf(false) }
            SettingRow("Remove all downloads", if (confirm) "Press again to remove" else "", palette) {
                if (confirm) offline.removeAll() else confirm = true
            }
        }
        items(offline.cards, key = { "dl_${it.slug}" }) { card ->
            var confirm by remember { mutableStateOf(false) }
            SettingRow(
                card.title,
                if (confirm) "Press again to remove" else downloadDetail(card.state, offline.waitingForNetwork, offline.wifiOnly),
                palette,
            ) { if (confirm) offline.remove(card.slug) else confirm = true }
        }
        if (adult) {
            item(key = "stream_cache") {
                SettingRow("Streaming cache", "${formatBytes(controls.usedBytes)} of ${cacheChoiceLabel(controls.limitMb)}", palette) {
                    scope.launch { controls.choose(CACHE_SIZE_CHOICES_MB.after(controls.limitMb)) }
                }
            }
            item(key = "clear_cache") {
                SettingRow("Clear streaming cache", "", palette) { scope.launch { controls.clear() } }
            }
        }
    }
}

/**
 * Android 13+ shows the download progress notification only with this permission. Asked the first time a
 * download starts, and once: if it is denied, downloads still run, just without the notification.
 */
fun requestNotificationPermissionOnce(activity: android.app.Activity) {
    if (android.os.Build.VERSION.SDK_INT < 33) return
    val prefs = activity.getSharedPreferences("lantern_prefs", android.content.Context.MODE_PRIVATE)
    if (prefs.getBoolean("asked_notifications", false)) return
    if (activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
    prefs.edit().putBoolean("asked_notifications", true).apply()
    activity.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4711)
}
