package app.lantern.player

import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import androidx.media3.datasource.cache.ContentMetadata
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Whether the last call to our server got through. Set by the API calls; read by the offline rules. */
object ConnectionState {
    @Volatile var offline = false
        private set

    /** Set when a call works again after a failure, so one sync runs soon. Cleared by [takeReconnected]. */
    @Volatile private var reconnected = false

    fun markOffline() { offline = true }

    fun markOnline() {
        if (offline) reconnected = true
        offline = false
    }

    fun takeReconnected(): Boolean = reconnected.also { reconnected = false }
}

data class ManifestFile(val n: Int, val url: String, val sizeBytes: Long)

data class ManifestTrack(
    val n: Int,
    val title: String,
    val url: String,
    val duration: Double,
    val startSec: Double?,
    val endSec: Double?,
)

/** What the library knows about a book that the offline manifest does not carry. */
data class CardMeta(
    val category: String = "stories",
    val languages: String = "en",
    val description: String = "",
    val collections: List<String> = emptyList(),
) {
    companion object {
        fun of(card: LanternCard) = CardMeta(card.category, card.languages, card.description, card.collections)
    }
}

data class ManifestCard(
    val slug: String,
    val cardId: String,
    val title: String,
    val author: String,
    val version: String,
    val coverUrl: String,
    val sizeBytes: Long,
    val files: List<ManifestFile>,
    val tracks: List<ManifestTrack>,
    val meta: CardMeta,
    /** The book's gain in dB for even volume (0 when none); kept so a downloaded book has it with no server. */
    val gainDb: Double = 0.0,
)

data class OfflineManifest(
    val generatedAt: Double,
    val validUntil: Double,
    val rules: OfflineRules,
    /** off, shelf, picked or all. */
    val mode: String,
    val versions: Map<String, String>,
    /** Bytes of each allowed book, when the server knows them. */
    val sizes: Map<String, Long> = emptyMap(),
)

private fun JSONObject.stringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

private fun JSONObject.doubleOrNull(key: String): Double? = if (has(key) && !isNull(key)) optDouble(key) else null

private fun JSONObject.intOrNull(key: String): Int? = if (has(key) && !isNull(key)) optInt(key) else null

fun parseOfflineManifest(raw: String): OfflineManifest {
    val o = JSONObject(raw)
    val r = o.optJSONObject("rules") ?: JSONObject()
    val rules = OfflineRules(
        restricted = r.optBoolean("restricted", false),
        dailyLimitMinutes = r.intOrNull("dailyLimitMinutes"),
        quietStart = r.stringOrNull("quietStart"),
        quietEnd = r.stringOrNull("quietEnd"),
        storyLock = r.optBoolean("storyLock", false),
        storyLockSlug = r.stringOrNull("storyLockSlug"),
        curated = r.optBoolean("curated", false),
        remainingTodaySeconds = r.doubleOrNull("remainingTodaySeconds"),
        listenedTodaySeconds = r.optDouble("listenedTodaySeconds", 0.0),
        serverTime = r.optDouble("serverTime", 0.0),
        utcOffsetMinutes = r.optInt("utcOffsetMinutes", 0),
        todayStartsAt = r.doubleOrNull("todayStartsAt"),
    )
    val versions = buildMap {
        val arr = o.optJSONArray("cards") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            put(c.getString("slug"), c.optString("version", ""))
        }
    }
    val sizes = buildMap {
        val arr = o.optJSONArray("cards") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            c.optLong("sizeBytes", 0L).takeIf { it > 0 }?.let { put(c.getString("slug"), it) }
        }
    }
    return OfflineManifest(
        generatedAt = o.optDouble("generatedAt", 0.0),
        validUntil = o.optDouble("validUntil", 0.0),
        rules = rules,
        mode = o.optJSONObject("offline")?.optString("mode", "all") ?: "all",
        versions = versions,
        sizes = sizes,
    )
}

fun parseManifestCard(o: JSONObject): ManifestCard {
    val files = buildList {
        val arr = o.optJSONArray("files") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            add(ManifestFile(f.optInt("n", i + 1), f.optString("url"), f.optLong("sizeBytes", 0L)))
        }
    }
    val tracks = buildList {
        val arr = o.optJSONArray("tracks") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val t = arr.getJSONObject(i)
            add(
                ManifestTrack(
                    n = t.optInt("n", i + 1),
                    title = t.optString("title", "Track ${i + 1}"),
                    url = t.optString("url"),
                    duration = t.optDouble("duration", 0.0),
                    startSec = t.doubleOrNull("startSec"),
                    endSec = t.doubleOrNull("endSec"),
                )
            )
        }
    }
    val m = o.optJSONObject("meta")
    return ManifestCard(
        slug = o.getString("slug"),
        cardId = o.optString("cardId", ""),
        title = o.optString("title", o.getString("slug")),
        author = o.optString("author", ""),
        version = o.optString("version", ""),
        coverUrl = o.optString("coverFile", ""),
        sizeBytes = o.optLong("sizeBytes", 0L),
        files = files,
        tracks = tracks,
        gainDb = gainDbOf(o.opt("gainDb")),
        meta = CardMeta(
            category = m?.optString("category", "stories") ?: "stories",
            languages = m?.optString("languages", "en") ?: "en",
            description = m?.optString("description", "") ?: "",
            collections = m?.optJSONArray("collections")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(),
        ),
    )
}

/** A downloaded (or downloading) book as the Downloads list shows it. */
data class DownloadedCard(
    val slug: String,
    val title: String,
    val author: String,
    val version: String,
    val coverFile: String?,
    val state: CardDownloadState,
)

/**
 * Everything offline on this device for the signed-in person: downloaded books (media3 DownloadManager over a
 * non-evicting cache), the stored manifest (the rules a child follows without a connection), listening done
 * offline (waiting to sync), and local progress. Files live in `files/offline/<user id>/`.
 */
@OptIn(UnstableApi::class)
class Offline private constructor(private val app: Context) {
    companion object {
        @Volatile private var instance: Offline? = null

        fun get(context: Context): Offline =
            instance ?: synchronized(this) { instance ?: Offline(context.applicationContext).also { instance = it } }
    }

    private val prefs = app.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val downloadsById = ConcurrentHashMap<String, Download>()
    @Volatile private var indexLoaded = false

    private var userId: String? = null
    private var records = LinkedHashMap<String, ManifestCard>()
    private var coverFiles = HashMap<String, String>()

    /** The Downloads list for the signed-in person, newest request last. */
    var cards by mutableStateOf<List<DownloadedCard>>(emptyList())
        private set
    private var states by mutableStateOf<Map<String, CardDownloadState>>(emptyMap())

    /** The latest manifest from the server (what this person may keep offline, and a child's rules). */
    var manifest by mutableStateOf<OfflineManifest?>(null)
        private set

    /** An adult signed in (children follow the manifest rules). */
    var adult by mutableStateOf(true)
        private set

    var wifiOnly by mutableStateOf(prefs.getBoolean("downloads_wifi_only", true))
        private set

    /** Downloads are queued for Wi-Fi (or a connection) that is not there yet. */
    var waitingForNetwork by mutableStateOf(false)
        private set

    var downloadBytes by mutableStateOf(0L)
        private set

    // ---- Keep my shelf on this phone (per person on this device) ----

    /** "Keep my shelf on this phone" is on for the signed-in person. Off by default. */
    var shelfOn by mutableStateOf(false)
        private set

    /** The size limit for the books kept for the signed-in person, in GB. */
    var shelfGb by mutableStateOf(DEFAULT_SHELF_LIMIT_GB)
        private set

    /** How many wanted books did not fit at the last run. */
    var shelfDidntFit by mutableStateOf(0)
        private set

    /** The books this person's phone saved by itself, and those this person removed by hand (kept away). */
    private var autoSlugs = LinkedHashSet<String>()
    private var dismissedSlugs = LinkedHashSet<String>()

    /** The book that is open in the player right now (set from the playback ticks), or null. */
    @Volatile private var nowPlaying: String? = null

    /** Cuts offline listening into events to sync. */
    val recorder = ListenRecorder({ UUID.randomUUID().toString() })

    /**
     * Cuts all listening, online or not, into spans kept on the device for a couple of days. The server counts
     * online listening itself, but a manifest taken a few minutes before the connection dropped does not know it,
     * so the offline daily limit adds these spans since the manifest's `serverTime`. Never sent anywhere.
     */
    private val spanRecorder = ListenRecorder({ "span" })

    val manager: DownloadManager by lazy {
        DownloadManager(
            app,
            MediaCaches.databaseProvider(app),
            MediaCaches.downloadCache(app),
            MediaCaches.upstream(app),
            Executors.newFixedThreadPool(2),
        ).also { m ->
            m.maxParallelDownloads = 2
            m.requirements = requirementsFor(wifiOnly)
            m.resumeDownloads()
            m.addListener(object : DownloadManager.Listener {
                override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
                    downloadsById[download.request.id] = download
                    publish()
                    schedulePoll()
                }

                override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                    downloadsById.remove(download.request.id)
                    publish()
                }

                override fun onRequirementsStateChanged(downloadManager: DownloadManager, requirements: Requirements, notMetRequirements: Int) {
                    waitingForNetwork = notMetRequirements != 0
                }
            })
        }
    }

    private fun requirementsFor(wifi: Boolean) =
        Requirements(if (wifi) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)

    fun chooseWifiOnly(on: Boolean) {
        wifiOnly = on
        prefs.edit().putBoolean("downloads_wifi_only", on).apply()
        manager.requirements = requirementsFor(on)
    }

    val deviceId: String
        get() = prefs.getString("offline_device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("offline_device_id", it).apply()
        }

    // ---- Files ----

    private fun userDir(uid: String) = File(app.filesDir, "offline/${uid.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifEmpty { "x" }}")

    private fun cardFile(uid: String, slug: String) = File(userDir(uid), "cards/${slug.filter { it.isLetterOrDigit() || it == '-' || it == '_' }}.json")

    private fun coverFile(uid: String, slug: String) = File(userDir(uid), "covers/${slug.filter { it.isLetterOrDigit() || it == '-' || it == '_' }}.jpg")

    private fun writeAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) { file.writeText(text); tmp.delete() }
    }

    // ---- Who is signed in ----

    /** Loads the stored downloads and manifest for [uid]. Safe to call again; nothing happens when it is the same person. */
    fun bind(uid: String?, isAdult: Boolean) {
        synchronized(lock) {
            adult = isAdult
            if (uid == userId) return
            userId = uid
            records = LinkedHashMap()
            coverFiles = HashMap()
            manifest = null
            autoSlugs = LinkedHashSet()
            dismissedSlugs = LinkedHashSet()
            shelfOn = uid != null && prefs.getBoolean("shelf_on_$uid", false)
            shelfGb = if (uid != null) shelfLimitOrDefault(prefs.getInt("shelf_gb_$uid", DEFAULT_SHELF_LIMIT_GB)) else DEFAULT_SHELF_LIMIT_GB
            shelfDidntFit = if (uid != null) prefs.getInt("shelf_didnt_fit_$uid", 0) else 0
            if (uid != null) {
                readAuto(uid).let { (auto, dismissed) -> autoSlugs = LinkedHashSet(auto); dismissedSlugs = LinkedHashSet(dismissed) }
                File(userDir(uid), "cards").listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.lastModified() }?.forEach { f ->
                    runCatching {
                        val o = JSONObject(f.readText())
                        val c = parseManifestCard(o)
                        records[c.slug] = c
                        o.optString("coverFile").takeIf { it.isNotEmpty() }?.let { coverFiles[c.slug] = it }
                    }
                }
                runCatching { manifest = parseOfflineManifest(File(userDir(uid), "manifest.json").readText()) }
            }
        }
        publish()
    }

    // ---- Auto-saved books ----

    private fun autoFile(uid: String) = File(userDir(uid), "auto.json")

    private fun readAuto(uid: String): Pair<List<String>, List<String>> = runCatching {
        val o = JSONObject(autoFile(uid).readText())
        fun list(key: String) = o.optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
        list("auto") to list("dismissed")
    }.getOrDefault(emptyList<String>() to emptyList())

    /** Writes the auto-saved and kept-away lists of the signed-in person. Call with [lock] held. */
    private fun writeAuto(uid: String) {
        writeAtomic(autoFile(uid), JSONObject().put("auto", JSONArray(autoSlugs.toList())).put("dismissed", JSONArray(dismissedSlugs.toList())).toString())
    }

    private fun safeSlug(slug: String) = slug.filter { it.isLetterOrDigit() || it == '-' || it == '_' }

    /** The id of the person the store is bound to, or null. */
    fun currentUserId(): String? = synchronized(lock) { userId }

    fun playingSlug(): String? = nowPlaying

    /** Slugs that anybody on this phone saved by hand: a saved book that is not auto-saved, for this person or any other. */
    fun handSavedByAnyone(): Set<String> {
        val out = HashSet<String>()
        val me: String?
        synchronized(lock) {
            me = userId
            records.keys.filterNotTo(out) { it in autoSlugs }
        }
        File(app.filesDir, "offline").listFiles()?.forEach { dir ->
            if (me != null && dir == userDir(me)) return@forEach
            val auto = runCatching { readAutoIn(dir).first.map { safeSlug(it) }.toSet() }.getOrDefault(emptySet())
            File(dir, "cards").listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
                if (f.nameWithoutExtension !in auto) out += f.nameWithoutExtension
            }
        }
        return out
    }

    private fun readAutoIn(dir: File): Pair<List<String>, List<String>> = runCatching {
        val o = JSONObject(File(dir, "auto.json").readText())
        fun list(key: String) = o.optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
        list("auto") to list("dismissed")
    }.getOrDefault(emptyList<String>() to emptyList())

    /** What the auto-save needs to decide: this person's saved books, auto-saved ones with their sizes, and kept-away ones. */
    class ShelfSnapshot(val saved: Set<String>, val auto: Map<String, Long>, val dismissed: Set<String>)

    fun shelfSnapshot(): ShelfSnapshot = synchronized(lock) {
        val auto = autoSlugs.filter { it in records }.associateWith { slug ->
            records.getValue(slug).let { c -> c.sizeBytes.takeIf { it > 0 } ?: c.files.sumOf { it.sizeBytes } }
        }
        ShelfSnapshot(records.keys.toSet(), auto, dismissedSlugs.toSet())
    }

    fun unsyncedSlugs(): Set<String> = pendingEvents().map { it.slug }.toSet()

    fun freeBytes(): Long = runCatching { android.os.StatFs(app.filesDir.path).availableBytes }.getOrDefault(0L)

    fun setShelfLimit(gb: Int) {
        val uid = synchronized(lock) { userId } ?: return
        shelfGb = shelfLimitOrDefault(gb)
        prefs.edit().putInt("shelf_gb_$uid", shelfGb).apply()
    }

    /** Turns auto-save on. Turning it off goes through [turnShelfOff], which decides what happens to the books. */
    fun turnShelfOn() {
        val uid = synchronized(lock) { userId } ?: return
        shelfOn = true
        prefs.edit().putBoolean("shelf_on_$uid", true).apply()
    }

    /** Turns auto-save off. With [removeThem] the auto-saved books go (but never one that must stay); the rest become ordinary saved books. */
    fun turnShelfOff(removeThem: Boolean) {
        val uid = synchronized(lock) { userId } ?: return
        shelfOn = false
        prefs.edit().putBoolean("shelf_on_$uid", false).apply()
        val byAnyone = handSavedByAnyone()
        val autos = synchronized(lock) { autoSlugs.toSet() }
        val plan = planTurnOff(autos, byAnyone, nowPlaying, unsyncedSlugs(), removeThem)
        plan.remove.forEach { removeRecord(it, dismiss = false) }
        synchronized(lock) {
            if (userId != uid) return
            autoSlugs.clear()
            dismissedSlugs.clear()
            writeAuto(uid)
        }
        noteShelfDidntFit(0)
        publish()
    }

    fun noteShelfDidntFit(n: Int) {
        val uid = synchronized(lock) { userId } ?: return
        shelfDidntFit = n
        prefs.edit().putInt("shelf_didnt_fit_$uid", n).apply()
    }

    /** Removes a book the auto-save saved: never one saved by hand, and never kept away (it was not the person's choice). */
    fun removeAuto(slug: String) {
        val isAuto = synchronized(lock) { slug in autoSlugs }
        if (isAuto) removeRecord(slug, dismiss = false)
    }

    /** Forgets books that are no longer wanted at all, so they may come back if they are wanted again. */
    fun undismiss(slugs: Set<String>) {
        if (slugs.isEmpty()) return
        synchronized(lock) {
            val uid = userId ?: return
            if (dismissedSlugs.removeAll(slugs)) writeAuto(uid)
        }
    }

    /** The state line for the Downloads screen, or null when it may not show yet (nobody chosen at the picker). */
    fun shelfLine(mayShow: Boolean): String? {
        if (!mayShow || !shelfOn) return null
        val autos = shelfSnapshot().auto.keys
        val live = cards.filter { it.slug in autos }
        return shelfStatusLine(
            books = live.size,
            bytes = live.sumOf { it.state.bytes },
            didntFit = shelfDidntFit,
            waiting = waitingForNetwork,
            wifiOnly = wifiOnly,
            unfinished = live.count { it.state.status != DownloadStatus.DOWNLOADED },
        )
    }

    private fun loadIndex() {
        if (indexLoaded) return
        synchronized(lock) {
            if (indexLoaded) return
            runCatching {
                manager.downloadIndex.getDownloads().use { c -> while (c.moveToNext()) c.download.let { downloadsById[it.request.id] = it } }
            }
            indexLoaded = true
        }
    }

    // ---- State for the screens ----

    fun stateOf(slug: String): CardDownloadState = states[slug] ?: CardDownloadState.NONE

    private fun partOf(file: ManifestFile): FilePart {
        val id = stableCacheKey(file.url)
        val d = downloadsById[id] ?: return FilePart(PartState.QUEUED, 0L, file.sizeBytes)
        val total = if (d.contentLength > 0) d.contentLength else file.sizeBytes
        return when (d.state) {
            Download.STATE_COMPLETED -> FilePart(PartState.DONE, total, total)
            Download.STATE_DOWNLOADING -> FilePart(PartState.RUNNING, d.bytesDownloaded, total)
            Download.STATE_FAILED -> FilePart(PartState.FAILED, d.bytesDownloaded, total)
            else -> FilePart(PartState.QUEUED, d.bytesDownloaded, total)
        }
    }

    private fun stateFor(card: ManifestCard): CardDownloadState {
        return aggregateParts(card.files.distinctBy { it.url }.map { partOf(it) }, card.sizeBytes)
    }

    /** Recomputes the lists the screens read. */
    private fun publish() {
        val snapshot = synchronized(lock) { records.values.toList() to HashMap(coverFiles) }
        val list = snapshot.first.map { c ->
            DownloadedCard(c.slug, c.title, c.author, c.version, snapshot.second[c.slug], stateFor(c))
        }
        val bytes = runCatching { MediaCaches.downloadUsedBytes(app) }.getOrDefault(0L)
        val apply = {
            cards = list
            states = list.associate { it.slug to it.state }
            downloadBytes = bytes
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else main.post(apply)
    }

    private val poll = object : Runnable {
        override fun run() {
            val live = manager.currentDownloads
            live.forEach { downloadsById[it.request.id] = it }
            publish()
            if (live.isNotEmpty()) main.postDelayed(this, 1000L)
        }
    }

    private fun schedulePoll() {
        main.removeCallbacks(poll)
        main.postDelayed(poll, 1000L)
    }

    /** Call when the Downloads list opens, so sizes and states are current. */
    fun refresh() {
        io.execute {
            loadIndex()
            publish()
            // Downloads left unfinished (the service stopped, or the app was closed): start it again.
            val unfinished = synchronized(lock) { records.values.toList() }.any { stateFor(it).status != DownloadStatus.DOWNLOADED }
            if (unfinished) runCatching { DownloadService.start(app, LanternDownloadService::class.java) }
            main.post { schedulePoll() }
        }
    }

    // ---- Downloading ----

    private fun addDownloads(card: ManifestCard) {
        card.files.map { it.url }.filter { it.isNotBlank() }.distinct().forEach { url ->
            val request = DownloadRequest.Builder(stableCacheKey(url), url.toUri())
                .setCustomCacheKey(stableCacheKey(url))
                .build()
            try {
                DownloadService.sendAddDownload(app, LanternDownloadService::class.java, request, false)
            } catch (e: Exception) {
                // Started from the background (the periodic sync): queue it; it runs when the app next opens.
                main.post { manager.addDownload(request) }
            }
        }
        main.post { schedulePoll() }
    }

    /** Fetches the card's offline manifest, stores it with its cover, and starts the downloads. */
    suspend fun download(api: LanternApi, slug: String, meta: CardMeta, auto: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val uid = synchronized(lock) { userId } ?: error("Not signed in")
            val raw = api.fetchOfflineCard(slug).getOrThrow()
            val o = JSONObject(raw)
            // Store full URLs, so playback and the downloader never depend on the server address again.
            o.optJSONArray("files")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { it.put("url", api.absUrl(it.optString("url")) ?: "") } }
            o.optJSONArray("tracks")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { it.put("url", api.absUrl(it.optString("url")) ?: "") } }
            o.put("meta", JSONObject().put("category", meta.category).put("languages", meta.languages)
                .put("description", meta.description).put("collections", JSONArray(meta.collections)))
            val cover = api.absUrl(o.optString("coverUrl").takeIf { !o.isNull("coverUrl") && it.isNotBlank() })
            val coverTarget = coverFile(uid, slug)
            if (cover != null && downloadCover(api, cover, coverTarget)) o.put("coverFile", coverTarget.absolutePath)
            val card = parseManifestCard(o)
            if (card.files.isEmpty() || card.files.any { it.url.isBlank() }) error("Nothing to download")
            synchronized(lock) {
                // The person changed while this loaded: the book is not theirs to receive.
                if (userId != uid) error("Person changed")
                if (auto && !shelfOn) error("Switched off")
                val savedByHand = slug in records && slug !in autoSlugs
                writeAtomic(cardFile(uid, slug), o.toString())
                records[slug] = card
                if (o.has("coverFile")) coverFiles[slug] = o.getString("coverFile") else coverFiles.remove(slug)
                // Saving by hand makes a book an ordinary saved one (and ends any "kept away"); an auto-save never takes over a hand-saved book.
                if (auto) {
                    if (!savedByHand) { autoSlugs += slug; dismissedSlugs -= slug }
                } else {
                    autoSlugs -= slug
                    dismissedSlugs -= slug
                }
                writeAuto(uid)
            }
            loadIndex()
            // A copy of another size is an older file under the same address.
            card.files.forEach { f ->
                val key = stableCacheKey(f.url)
                val length = ContentMetadata.getContentLength(MediaCaches.downloadCache(app).getContentMetadata(key))
                if (isStaleCopy(length, f.sizeBytes)) purgeAudio { it == key }
            }
            publish()
            addDownloads(card)
        }
    }

    private fun downloadCover(api: LanternApi, url: String, target: File): Boolean = runCatching {
        val b = Request.Builder().url(url)
        ServerAuth.headerFor(app, url)?.let { b.header("Authorization", it) }
        api.client.newCall(b.build()).execute().use { res ->
            if (!res.isSuccessful) return false
            target.parentFile?.mkdirs()
            res.body?.byteStream()?.use { input -> target.outputStream().use { input.copyTo(it) } }
            true
        }
    }.getOrDefault(false)

    private fun urlUsedElsewhere(url: String, exceptUid: String?, exceptSlug: String): Boolean {
        val base = File(app.filesDir, "offline")
        val key = stableCacheKey(url)
        base.listFiles()?.forEach { dir ->
            File(dir, "cards").listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
                val sameCard = dir == exceptUid?.let { userDir(it) } && f.nameWithoutExtension == exceptSlug
                if (!sameCard) {
                    val used = runCatching { parseManifestCard(JSONObject(f.readText())).files.any { stableCacheKey(it.url) == key } }.getOrDefault(false)
                    if (used) return true
                }
            }
        }
        return false
    }

    /**
     * Deletes a downloaded book by hand: its record, cover and (unless another profile keeps it) its audio.
     * An auto-saved book removed this way is kept away: it is not saved again while it is still wanted.
     */
    fun remove(slug: String) = removeRecord(slug, dismiss = true)

    /** [dismiss] is for a removal the person chose; rules, a new version and the auto-save itself pass false. */
    private fun removeRecord(slug: String, dismiss: Boolean) {
        val removed = synchronized(lock) {
            val uid = userId ?: return
            val card = records.remove(slug) ?: return
            coverFiles.remove(slug)
            cardFile(uid, slug).delete()
            coverFile(uid, slug).delete()
            if (autoSlugs.remove(slug) && dismiss) dismissedSlugs += slug
            writeAuto(uid)
            card
        }
        val uid = synchronized(lock) { userId }
        io.execute {
            removed.files.map { it.url }.distinct().forEach { url ->
                if (!urlUsedElsewhere(url, uid, slug)) {
                    val id = stableCacheKey(url)
                    try {
                        DownloadService.sendRemoveDownload(app, LanternDownloadService::class.java, id, false)
                    } catch (e: Exception) {
                        // Started from the background: remove it directly; the manager does the work.
                        main.post { manager.removeDownload(id) }
                    }
                }
            }
            publish()
        }
        publish()
    }

    fun removeAll() {
        synchronized(lock) { records.keys.toList() }.forEach { remove(it) }
    }

    fun isDownloaded(slug: String): Boolean = stateOf(slug).status == DownloadStatus.DOWNLOADED

    /**
     * Whether [uid] has at least one book saved in full and a stored manifest that reads, so that person can be opened
     * without a connection. Reads that person's folder and the download index; the bound person is left alone. Not for
     * the main thread.
     */
    fun hasUsableSavedBooks(uid: String): Boolean {
        loadIndex()
        val dir = userDir(uid)
        val manifestOk = runCatching { parseOfflineManifest(File(dir, "manifest.json").readText()) }.isSuccess
        if (!manifestOk) return false
        val downloaded = File(dir, "cards").listFiles { f -> f.name.endsWith(".json") }.orEmpty().count { f ->
            runCatching { stateFor(parseManifestCard(JSONObject(f.readText()))).status == DownloadStatus.DOWNLOADED }.getOrDefault(false)
        }
        return savedBooksUsable(downloaded, manifestOk)
    }

    // ---- Manifest and rules ----

    /** Stores a manifest from the server and returns the plan to match the downloads to it. */
    fun applyManifest(raw: String): ReconcilePlan {
        val parsed = parseOfflineManifest(raw)
        synchronized(lock) {
            val uid = userId ?: return ReconcilePlan(emptyList(), emptyList())
            writeAtomic(File(userDir(uid), "manifest.json"), raw)
            manifest = parsed
            return reconcile(records.mapValues { it.value.version }, parsed.versions)
        }
    }

    /** Applies a reconcile plan: deletes what the manifest no longer allows and fetches changed books again. */
    suspend fun applyPlan(api: LanternApi, plan: ReconcilePlan) {
        val (metas, autos) = synchronized(lock) { plan.redownload.associateWith { records[it]?.meta ?: CardMeta() } to autoSlugs.toSet() }
        plan.remove.forEach { removeRecord(it, dismiss = false) }
        plan.redownload.forEach { slug -> download(api, slug, metas[slug] ?: CardMeta(), auto = slug in autos) }
    }

    /** What the offline rules say right now, or null when no manifest is stored. */
    fun verdict(nowMs: Long = System.currentTimeMillis()): OfflineVerdict? {
        val m = manifest ?: return null
        val uid = synchronized(lock) { userId } ?: return null
        return offlineVerdict(m.rules, m.validUntil, adult, nowMs / 1000.0, listenSpans(uid))
    }

    /** The `Rest` to show while offline, or null (listening is fine, or there is no manifest). */
    fun offlineRest(): Rest? = verdict()?.let { restFor(it, System.currentTimeMillis()) }

    // ---- Offline library ----

    private fun progressFile(uid: String) = File(userDir(uid), "progress.json")

    private fun readProgress(uid: String): JSONObject = runCatching { JSONObject(progressFile(uid).readText()) }.getOrDefault(JSONObject())

    /** Keeps the newest known position of a book, so the offline library resumes where the person left off. */
    fun noteProgress(slug: String, track: Int, position: Double, updatedAt: Double) {
        val uid = synchronized(lock) { userId } ?: return
        synchronized(lock) {
            val all = readProgress(uid)
            val cur = all.optJSONObject(slug)
            if (cur != null && cur.optDouble("updatedAt", 0.0) >= updatedAt) return
            all.put(slug, JSONObject().put("track", track).put("position", position).put("updatedAt", updatedAt))
            writeAtomic(progressFile(uid), all.toString())
        }
    }

    // ---- A card whose audio was swapped (a podcast card that was refreshed) ----

    /** The audio of [slug] on this device, saved or streamed, is under addresses that now mean other tracks. */
    private fun purgeAudio(keys: (String) -> Boolean) {
        val saved = MediaCaches.downloadCache(app)
        val streamed = MediaCaches.streamCache(app)
        val stale = (saved.keys + streamed.keys).filter(keys).toSet()
        stale.forEach { key ->
            runCatching { saved.removeResource(key) }
            runCatching { streamed.removeResource(key) }
            // Also forgets that it was downloaded, so it is fetched again rather than taken as complete.
            try {
                DownloadService.sendRemoveDownload(app, LanternDownloadService::class.java, key, false)
            } catch (e: Exception) {
                main.post { manager.removeDownload(key) }
            }
            downloadsById.remove(key)
        }
    }

    /**
     * Compares each card file's size with the last one seen. A changed one loses its audio and place on this phone, and
     * a saved book is fetched again; if that fails, the next sync does it.
     */
    private fun noteContent(api: LanternApi, library: List<LanternCard>) {
        val sizes = library.filter { it.archiveSize > 0 }.associate { it.slug to it.archiveSize }
        // A new track order gives the same file another layout; ABS books say so only this way.
        val orders = library.associate { it.slug to (it.tracksChangedAt ?: 0.0) }
        if (orders.isEmpty()) return
        // Books of one file whose chapters only moved: the audio and the places in it are still right.
        var kept = emptySet<String>()
        val swapped = synchronized(lock) {
            val stored = runCatching { JSONObject(prefs.getString("card_content", null) ?: "{}") }.getOrDefault(JSONObject())
            val known = stored.keys().asSequence().associateWith { stored.optLong(it) }
            sizes.forEach { (slug, size) -> stored.put(slug, size) }
            val was = runCatching { JSONObject(prefs.getString("card_order", null) ?: "{}") }.getOrDefault(JSONObject())
            val knownOrders = was.keys().asSequence().associateWith { was.optDouble(it) }
            orders.forEach { (slug, at) -> was.put(slug, at) }
            prefs.edit().putString("card_content", stored.toString()).putString("card_order", was.toString()).apply()
            val resized = swappedCards(known, sizes)
            val reordered = reorderedCards(knownOrders, orders)
            kept = library.filter { c -> c.slug in reordered && c.slug !in resized && c.tracks.map { it.audioUrl }.distinct().size == 1 }.map { it.slug }.toSet()
            (resized + reordered).distinct()
        }
        swapped.forEach { slug ->
            if (slug !in kept) purgeAudio { isCardAudioKey(it, slug) }
            val again = synchronized(lock) {
                val uid = userId ?: return@synchronized null
                val all = readProgress(uid)
                if (slug !in kept && all.remove(slug) != null) writeAtomic(progressFile(uid), all.toString())
                records[slug]?.let { it.meta to (slug in autoSlugs) }
            }
            publish()
            if (again != null) CoroutineScope(Dispatchers.IO).launch { download(api, slug, again.first, auto = again.second) }
        }
    }

    /** From a library the server just sent: the progress of the books that are on this device. */
    fun noteLibrary(api: LanternApi, library: List<LanternCard>) {
        noteContent(api, library)
        val slugs = synchronized(lock) { records.keys.toSet() }
        library.filter { it.slug in slugs }.forEach { c ->
            c.progress?.let { noteProgress(c.slug, it.trackNum, it.positionSec, it.updatedAt) }
            noteGain(c.slug, c.gainDb)
        }
    }

    /**
     * The gain is not part of a book's version (a new measurement must not download the audio again), so a saved
     * copy learns it from the library here, and keeps it for listening with no server.
     */
    private fun noteGain(slug: String, gainDb: Double) {
        synchronized(lock) {
            val uid = userId ?: return
            val record = records[slug] ?: return
            if (record.gainDb == gainDb) return
            runCatching {
                val file = cardFile(uid, slug)
                writeAtomic(file, JSONObject(file.readText()).put("gainDb", gainDb).toString())
            }.onFailure { return }
            records[slug] = record.copy(gainDb = gainDb)
        }
    }

    /** The downloaded books as library cards, with local covers and progress; empty when nothing is downloaded. */
    fun offlineLibrary(): List<LanternCard> {
        loadIndex()
        val uid = synchronized(lock) { userId } ?: return emptyList()
        val rules = manifest?.rules ?: OfflineRules()
        val (snapshot, covers) = synchronized(lock) { records.values.toList() to HashMap(coverFiles) }
        val progress = synchronized(lock) { readProgress(uid) }
        val cards = snapshot.filter { stateFor(it).status == DownloadStatus.DOWNLOADED }.map { c ->
            val tracks = c.tracks.map { LanternTrack(it.n, it.title, it.duration, null, it.url, it.startSec, it.endSec) }
            val p = progress.optJSONObject(c.slug)?.let {
                val trackNum = it.optInt("track", 1)
                val total = tracks.firstOrNull { t -> t.num == trackNum }?.duration ?: 0.0
                LanternProgress(trackNum, it.optDouble("position", 0.0), total, false, it.optDouble("updatedAt", 0.0))
            }
            LanternCard(
                slug = c.slug,
                archiveName = "",
                archiveSize = 0L,
                title = c.title,
                author = c.author,
                cardId = c.cardId,
                category = c.meta.category,
                languages = c.meta.languages,
                description = c.meta.description,
                coverUrl = covers[c.slug]?.let { "file://$it" },
                thumbUrl = covers[c.slug]?.let { "file://$it" },
                tracks = tracks,
                progress = p,
                totalDurationSec = tracks.sumOf { it.duration },
                collections = c.meta.collections,
                version = c.version,
                chapterTracks = tracks.any { it.startSec != null },
                gainDb = c.gainDb,
            )
        }
        return offlineShelf(cards, { it.slug }, rules, adult)
    }

    // ---- Listening events (waiting to sync) ----

    private fun eventsFile(uid: String) = File(userDir(uid), "events.json")

    private fun readEvents(uid: String): List<ListenEvent> = runCatching {
        val arr = JSONArray(eventsFile(uid).readText())
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ListenEvent(o.getString("id"), o.getString("slug"), o.getInt("track"), o.getDouble("position"), o.getDouble("seconds"), o.getDouble("startedAt"), o.getDouble("endedAt"))
        }
    }.getOrDefault(emptyList())

    private fun writeEvents(uid: String, events: List<ListenEvent>) {
        val arr = JSONArray()
        events.forEach {
            arr.put(JSONObject().put("id", it.id).put("slug", it.slug).put("track", it.track).put("position", it.position)
                .put("seconds", it.seconds).put("startedAt", it.startedAt).put("endedAt", it.endedAt))
        }
        writeAtomic(eventsFile(uid), arr.toString())
    }

    /** Every book [uid] has saved here, done or under way; null when the store is bound to somebody else. */
    fun savedSlugs(uid: String): List<String>? = synchronized(lock) { if (userId == uid) records.keys.toList() else null }

    fun pendingEvents(): List<ListenEvent> {
        val uid = synchronized(lock) { userId } ?: return emptyList()
        return synchronized(lock) { readEvents(uid) }
    }

    /** Forgets events the server has dealt with (accepted, duplicate or rejected). */
    fun dropEvents(ids: Set<String>) {
        val uid = synchronized(lock) { userId } ?: return
        synchronized(lock) { writeEvents(uid, readEvents(uid).filterNot { it.id in ids }) }
    }

    private fun spansFile(uid: String) = File(userDir(uid), "spans.json")

    private fun readSpans(uid: String): List<ListenSpan> = runCatching {
        val arr = JSONArray(spansFile(uid).readText())
        List(arr.length()) { i -> arr.getJSONObject(i).let { ListenSpan(it.getDouble("at"), it.getDouble("sec")) } }
    }.getOrDefault(emptyList())

    private fun appendSpans(uid: String, added: List<ListenSpan>) {
        val keepAfter = System.currentTimeMillis() / 1000.0 - 2 * 86400
        val arr = JSONArray()
        (readSpans(uid) + added).filter { it.startedAt >= keepAfter }.forEach { arr.put(JSONObject().put("at", it.startedAt).put("sec", it.seconds)) }
        writeAtomic(spansFile(uid), arr.toString())
    }

    private fun listenSpans(uid: String): List<ListenSpan> =
        synchronized(lock) { readSpans(uid) } + listOfNotNull(spanRecorder.openSpan())

    /**
     * Called about twice a second while a book plays. Listening done without a connection to a downloaded book
     * is cut into events (about a minute each, and at pause or stop); online, the server's own heartbeat counts.
     */
    fun recordTick(slug: String?, track: Int, positionSec: Double, playing: Boolean) {
        nowPlaying = slug
        val uid = synchronized(lock) { userId } ?: return
        val all = spanRecorder.tick(if (playing) slug else null, track, positionSec, playing, System.currentTimeMillis() / 1000.0)
        if (all.isNotEmpty()) io.execute { synchronized(lock) { appendSpans(uid, all.map { ListenSpan(it.startedAt, it.seconds) }) } }
        val active = playing && slug != null && ConnectionState.offline && isDownloaded(slug)
        val events = recorder.tick(if (active) slug else null, track, positionSec, active, System.currentTimeMillis() / 1000.0)
        if (events.isEmpty()) return
        io.execute {
            synchronized(lock) { writeEvents(uid, readEvents(uid) + events) }
            events.forEach { noteProgress(it.slug, it.track, it.position, it.endedAt) }
        }
    }

    // ---- Sync bookkeeping ----

    fun lastSyncMs(): Long = prefs.getLong("offline_last_sync", 0L)

    fun markSynced() = prefs.edit().putLong("offline_last_sync", System.currentTimeMillis()).apply()
}

/** Sends offline listening to the server and matches the downloads to the fresh manifest. */
object OfflineSync {
    private val running = Mutex()
    private const val EVERY_MS = 5 * 60_000L

    /** Keeps the shelf soon after the shelf, Up Next or the setting changed; nothing else is synced. */
    suspend fun runShelf(api: LanternApi): Boolean = withContext(Dispatchers.IO) {
        val saved = api.savedUser ?: return@withContext false
        if (api.token == null) return@withContext false
        val offline = Offline.get(api.appContext)
        offline.bind(saved.id, saved.role != "kid")
        if (!offline.shelfOn) return@withContext false
        // No rules stored yet (just switched on): a full sync fetches them and then keeps the shelf.
        if (offline.manifest == null) return@withContext run(api, force = true)
        ShelfSync.run(api, offline)
    }

    /**
     * Runs at app start, after a library refresh works, when the connection comes back and from the periodic
     * worker. Skips when nothing is waiting to send and the manifest is under five minutes old, unless [force].
     * That keeps the stored rules close to the server's, so a child offline cannot overspend the daily limit.
     * Returns whether a sync completed.
     */
    suspend fun run(api: LanternApi, force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val saved = api.savedUser ?: return@withContext false
        // A session, or a child opened with no connection (their session is renewed when the server is back).
        if (api.signedInUserId != saved.id) return@withContext false
        val offline = Offline.get(api.appContext)
        offline.bind(saved.id, saved.role != "kid")
        if (!running.tryLock()) return@withContext false
        try {
            val reconnected = ConnectionState.takeReconnected()
            val pending = offline.pendingEvents()
            val stale = System.currentTimeMillis() - offline.lastSyncMs() > EVERY_MS || offline.manifest == null
            if (!force && !reconnected && pending.isEmpty() && !stale) return@withContext false
            // Before the manifest is asked for, so it keeps saved books that were outgrown. A failure changes nothing here.
            offline.savedSlugs(saved.id)?.let { api.reportSavedBooks(offline.deviceId, it, asUser = saved.id) }
            val batches = pending.chunked(SYNC_BATCH).ifEmpty { listOf(emptyList()) }
            var manifestRaw: String? = null
            for ((i, batch) in batches.withIndex()) {
                val last = i == batches.lastIndex
                val result = api.syncOffline(offline.deviceId, batch, includeManifest = last, asUser = saved.id).getOrElse { return@withContext false }
                // Accepted, duplicate or rejected: the server has dealt with every one of them.
                offline.dropEvents(batch.map { it.id }.toSet())
                if (last) manifestRaw = result
            }
            manifestRaw?.let { raw ->
                val plan = offline.applyManifest(raw)
                offline.applyPlan(api, plan)
            }
            offline.markSynced()
            // Keeps the picker's stored list current (a PIN added since, a child removed) for a launch with no connection.
            if (api.familyToken != null) api.fetchProfiles()
            // Listening is sent and the rules are fresh: keep the shelf.
            if (offline.shelfOn) runCatching { ShelfSync.run(api, offline) }
            true
        } finally {
            running.unlock()
        }
    }
}
