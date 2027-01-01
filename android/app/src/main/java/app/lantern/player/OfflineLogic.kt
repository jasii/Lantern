package app.lantern.player

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/*
 * Pure logic for offline listening: the rules a child follows without a connection, the daily-limit math,
 * what to do with downloads after a sync, how a chapter maps to a clip of a file, and the cache size choices.
 * Nothing here touches Android, so it is unit tested directly.
 */

/** The `rules` block of the offline manifest (times are epoch seconds). */
data class OfflineRules(
    val restricted: Boolean = false,
    val dailyLimitMinutes: Int? = null,
    val quietStart: String? = null,
    val quietEnd: String? = null,
    val storyLock: Boolean = false,
    val storyLockSlug: String? = null,
    val curated: Boolean = false,
    val remainingTodaySeconds: Double? = null,
    val listenedTodaySeconds: Double = 0.0,
    val serverTime: Double = 0.0,
    val utcOffsetMinutes: Int = 0,
    val todayStartsAt: Double? = null,
)

/** Listening done on this device: when a chunk began and how many seconds it covers. */
data class ListenSpan(val startedAt: Double, val seconds: Double)

sealed class OfflineVerdict {
    data object Allowed : OfflineVerdict()
    data class Resting(val rest: Rest) : OfflineVerdict()
    /** A child's manifest is older than its `validUntil`: it must refresh before they can play offline. */
    data object ManifestExpired : OfflineVerdict()
}

private const val DAY_SEC = 86_400.0

fun parseHhmm(value: String?): Int? {
    val m = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$").matchEntire(value?.trim() ?: return null) ?: return null
    return m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
}

/** True when [minute] (of the day) falls inside start..end; the range may cross midnight (server `in_quiet_window`). */
fun inQuietWindow(minute: Int, start: Int?, end: Int?): Boolean {
    if (start == null || end == null || start == end) return false
    return if (start < end) minute in start until end else minute >= start || minute < end
}

/** The start of the server's local day that holds [nowSec], from the manifest (rolling forward by whole days). */
fun dayStartAt(rules: OfflineRules, nowSec: Double): Double {
    val base = rules.todayStartsAt ?: run {
        val off = rules.utcOffsetMinutes * 60.0
        Math.floor((rules.serverTime + off) / DAY_SEC) * DAY_SEC - off
    }
    val days = Math.floor((nowSec - base) / DAY_SEC)
    return base + days.coerceAtLeast(0.0) * DAY_SEC
}

/**
 * Seconds of listening left today, or null when there is no daily limit. On the manifest's own day it is
 * `remainingTodaySeconds` minus what was listened since `serverTime`; on a later day the limit starts over
 * and only listening since that midnight counts.
 */
fun remainingNow(rules: OfflineRules, nowSec: Double, spans: List<ListenSpan>): Double? {
    val limit = rules.dailyLimitMinutes?.takeIf { it > 0 } ?: return null
    val dayStart = dayStartAt(rules, nowSec)
    val manifestDay = rules.todayStartsAt ?: dayStartAt(rules, rules.serverTime)
    val left = if (dayStart <= manifestDay) {
        (rules.remainingTodaySeconds ?: (limit * 60.0)) - spans.filter { it.startedAt >= rules.serverTime }.sumOf { it.seconds }
    } else {
        limit * 60.0 - spans.filter { it.startedAt >= dayStart }.sumOf { it.seconds }
    }
    return left.coerceAtLeast(0.0)
}

/**
 * May this person listen now without a connection? Adults always may. A child follows the latest manifest:
 * quiet hours, then the daily limit, and nothing at all once the manifest has expired.
 */
fun offlineVerdict(
    rules: OfflineRules,
    validUntil: Double,
    adult: Boolean,
    nowSec: Double,
    spans: List<ListenSpan>,
): OfflineVerdict {
    if (adult) return OfflineVerdict.Allowed
    if (nowSec > validUntil) return OfflineVerdict.ManifestExpired
    if (!rules.restricted) return OfflineVerdict.Allowed
    val offset = ZoneOffset.ofTotalSeconds(rules.utcOffsetMinutes * 60)
    val wall = LocalDateTime.ofEpochSecond(Math.floor(nowSec).toLong(), 0, offset)
    val start = parseHhmm(rules.quietStart)
    val end = parseHhmm(rules.quietEnd)
    if (end != null && inQuietWindow(wall.hour * 60 + wall.minute, start, end)) {
        var until = wall.withHour(end / 60).withMinute(end % 60).withSecond(0).withNano(0)
        if (!until.isAfter(wall)) until = until.plusDays(1)
        return OfflineVerdict.Resting(Rest(RestReason.QUIET_HOURS, until.toInstant(offset)))
    }
    val left = remainingNow(rules, nowSec, spans)
    if (left != null && left <= 0.0) {
        val until = dayStartAt(rules, nowSec) + DAY_SEC
        return OfflineVerdict.Resting(Rest(RestReason.DAILY_LIMIT, Instant.ofEpochMilli((until * 1000).toLong())))
    }
    return OfflineVerdict.Allowed
}

/** The `Rest` to show for a verdict, or null when listening is fine. */
fun restFor(verdict: OfflineVerdict, nowMs: Long): Rest? = when (verdict) {
    OfflineVerdict.Allowed -> null
    is OfflineVerdict.Resting -> verdict.rest
    OfflineVerdict.ManifestExpired -> Rest(RestReason.OFFLINE_EXPIRED, Instant.ofEpochMilli(nowMs + 60_000L))
}

/** Story lock: a locked child plays that one book only (also offline). */
fun offlineCardAllowed(rules: OfflineRules, slug: String, adult: Boolean): Boolean {
    if (adult || !rules.restricted || !rules.storyLock) return true
    return rules.storyLockSlug != null && rules.storyLockSlug == slug
}

/** What the offline library shows a child: only downloaded books, and only the locked one under a story lock. */
fun <T> offlineShelf(cards: List<T>, slugOf: (T) -> String, rules: OfflineRules, adult: Boolean): List<T> =
    cards.filter { offlineCardAllowed(rules, slugOf(it), adult) }

/** Whether "Download" is offered for a card: the manifest (what this person may keep) decides for a child. */
fun canDownload(
    adult: Boolean,
    mode: String?,
    manifestSlugs: Set<String>?,
    slug: String,
    rules: OfflineRules? = null,
): Boolean {
    if (!adult && mode == "off") return false
    // Defence in depth: a story-locked child may only keep the locked book, whatever the manifest lists.
    if (!adult && rules != null && !offlineCardAllowed(rules, slug, adult = false)) return false
    if (manifestSlugs == null) return adult
    return slug in manifestSlugs
}

/** After a sync: downloads to delete and the ones to fetch again. */
data class ReconcilePlan(val remove: List<String>, val redownload: List<String>)

/**
 * [local] and [remote] map slug to card `version`. A download missing from the manifest is deleted; one whose
 * version changed is deleted and fetched again.
 */
fun reconcile(local: Map<String, String>, remote: Map<String, String>): ReconcilePlan {
    val missing = local.keys.filter { it !in remote }
    val changed = local.filter { (slug, version) -> remote[slug]?.let { it != version } == true }.keys.toList()
    return ReconcilePlan(remove = missing + changed, redownload = changed)
}

/** The clip of a file one chapter track covers, or null for an ordinary whole-file track. */
data class ClipMs(val startMs: Long, val endMs: Long?)

fun chapterClip(startSec: Double?, endSec: Double?): ClipMs? {
    if (startSec == null || startSec < 0) return null
    val end = endSec?.takeIf { it > startSec }
    return ClipMs((startSec * 1000).toLong(), end?.let { (it * 1000).toLong() })
}

// ---- Streaming cache size ----

const val DEFAULT_CACHE_MB = 2048

/** 0.5, 1, 2, 5 and 10 GB. */
val CACHE_SIZE_CHOICES_MB = listOf(512, 1024, 2048, 5120, 10240)

fun cacheChoiceOrDefault(savedMb: Int): Int = if (savedMb in CACHE_SIZE_CHOICES_MB) savedMb else DEFAULT_CACHE_MB

fun cacheChoiceLabel(mb: Int): String = if (mb % 1024 == 0) "${mb / 1024} GB" else "${mb / 1024.0} GB"

fun cacheLimitBytes(mb: Int): Long = mb.toLong() * 1024L * 1024L

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L * 1024L) return "${(bytes / 1024L).coerceAtLeast(if (bytes > 0) 1 else 0)} KB"
    val mb = bytes / (1024.0 * 1024.0)
    if (mb < 1024) return "${Math.round(mb)} MB"
    return String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0)
}

/** The stable cache key of a file URL: no query (a token there must not split the cache) and no fragment. */
fun stableCacheKey(url: String): String = url.substringBefore('#').substringBefore('?')

// ---- Download progress ----

enum class PartState { MISSING, QUEUED, RUNNING, DONE, FAILED }

/** One audio file of a card: its state, bytes so far and its size (0 when not known yet). */
data class FilePart(val state: PartState, val bytesDone: Long, val totalBytes: Long)

enum class DownloadStatus { NONE, QUEUED, DOWNLOADING, DOWNLOADED, FAILED }

data class CardDownloadState(val status: DownloadStatus, val fraction: Float, val bytes: Long) {
    companion object { val NONE = CardDownloadState(DownloadStatus.NONE, 0f, 0L) }
}

/** The state of a whole card from its files. A card without a file entry yet counts as queued. */
fun aggregateParts(parts: List<FilePart>, knownTotal: Long = 0L): CardDownloadState {
    if (parts.isEmpty()) return CardDownloadState.NONE
    val bytes = parts.sumOf { it.bytesDone }
    val total = parts.sumOf { it.totalBytes }.takeIf { it > 0 } ?: knownTotal
    val fraction = when {
        parts.all { it.state == PartState.DONE } -> 1f
        total > 0 -> (bytes.toDouble() / total).toFloat().coerceIn(0f, 0.99f)
        else -> 0f
    }
    val status = when {
        parts.any { it.state == PartState.FAILED } -> DownloadStatus.FAILED
        parts.all { it.state == PartState.DONE } -> DownloadStatus.DOWNLOADED
        parts.any { it.state == PartState.RUNNING } || parts.any { it.state == PartState.DONE } -> DownloadStatus.DOWNLOADING
        else -> DownloadStatus.QUEUED
    }
    return CardDownloadState(status, fraction, bytes)
}

// ---- Offline listening events ----

data class ListenEvent(
    val id: String,
    val slug: String,
    val track: Int,
    val position: Double,
    val seconds: Double,
    val startedAt: Double,
    val endedAt: Double,
)

const val SYNC_BATCH = 500

/** Cuts listening into chunks of [chunkSec] (and at pause, stop or a track change) as events to sync later. */
class ListenRecorder(private val newId: () -> String, private val chunkSec: Double = 60.0) {
    private class Open(val slug: String, val track: Int, val startedAt: Double) {
        var seconds = 0.0
        var position = 0.0
        var lastAt = startedAt
    }

    private var open: Open? = null

    /** The start and length of the chunk in progress (not stored yet), for the daily-limit math. */
    fun openSpan(): ListenSpan? = open?.let { ListenSpan(it.startedAt, it.seconds) }

    /** Call about twice a second. Returns the events that closed on this tick. */
    fun tick(slug: String?, track: Int, positionSec: Double, playing: Boolean, nowSec: Double): List<ListenEvent> {
        val out = mutableListOf<ListenEvent>()
        if (!playing || slug == null) {
            flush()?.let { out += it }
            return out
        }
        open?.let { if (it.slug != slug || it.track != track) flush()?.let { e -> out += e } }
        val cur = open ?: Open(slug, track, nowSec).also { open = it }
        val dt = (nowSec - cur.lastAt).coerceIn(0.0, 5.0)
        cur.seconds += dt
        cur.lastAt = nowSec
        cur.position = positionSec
        if (cur.seconds >= chunkSec) flush()?.let { out += it }
        return out
    }

    /** Closes the chunk in progress (nothing when it holds under a second). */
    fun flush(): ListenEvent? {
        val cur = open ?: return null
        open = null
        if (cur.seconds < 1.0) return null
        return ListenEvent(newId(), cur.slug, cur.track, cur.position, cur.seconds, cur.startedAt, cur.lastAt)
    }
}

/** Calls that should get chapter tracks: the library and cards, the offline manifest and sync, and heartbeats. */
fun wantsChapterTracks(path: String): Boolean =
    path == "/api/library" || path.startsWith("/api/library/") ||
        path == "/api/offline" || path.startsWith("/api/offline/") ||
        path == "/api/streams/heartbeat"
