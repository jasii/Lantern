package app.lantern.player

/*
 * Pure logic for showing what the streaming cache holds: which tracks of which books are cached, and how much.
 * Nothing here touches Android, so it is unit tested directly.
 */

/** A stretch of a file that is on the device. */
data class ByteSpan(val start: Long, val length: Long)

/** One audio file in the cache. [length] is its full size, or 0 when that is not known. */
data class CachedFile(val length: Long, val spans: List<ByteSpan>) {
    val bytes: Long get() = spans.sumOf { it.length }
}

data class CachedTrack(val num: Int, val title: String, val fraction: Float) {
    val whole: Boolean get() = fraction >= WHOLE_FRACTION
}

/** A book with audio in the streaming cache. [tracks] holds only the tracks with enough audio to mention. */
data class CachedBook(val slug: String, val title: String, val tracks: List<CachedTrack>, val trackCount: Int, val bytes: Long) {
    val whole: Boolean get() = tracks.size == trackCount && tracks.all { it.whole }
}

/** A chapter's place in its file is estimated from its times, so the last couple of percent are allowed to miss. */
private const val WHOLE_FRACTION = 0.98f

/** Less than this is only a file's header or a moment of buffering. */
private const val MIN_FRACTION = 0.03f

/** How much of bytes [from] until [to] is cached, from 0 to 1. */
fun cachedFraction(spans: List<ByteSpan>, from: Long, to: Long): Float {
    if (to <= from) return 0f
    val held = spans.sumOf { (minOf(it.start + it.length, to) - maxOf(it.start, from)).coerceAtLeast(0L) }
    return (held.toDouble() / (to - from)).toFloat().coerceIn(0f, 1f)
}

/**
 * What the cache holds of one book, or null when that is nothing worth showing. [fileOf] looks a file up by its
 * [stableCacheKey]. Chapters share one file, so a chapter's bytes are estimated from its share of the file's time.
 */
fun cachedBook(card: LanternCard, fileOf: (String) -> CachedFile?): CachedBook? {
    val tracks = mutableListOf<CachedTrack>()
    var bytes = 0L
    card.tracks.filter { it.audioUrl.isNotBlank() }.groupBy { stableCacheKey(it.audioUrl) }.forEach { (key, inFile) ->
        val file = fileOf(key) ?: return@forEach
        bytes += file.bytes
        if (file.length <= 0L) return@forEach
        val fileSec = inFile.maxOf { it.endSec ?: ((it.startSec ?: 0.0) + it.duration) }
        inFile.forEach { t ->
            val start = t.startSec
            val fraction = if (start == null || fileSec <= 0.0) {
                cachedFraction(file.spans, 0L, file.length)
            } else {
                val end = t.endSec ?: (start + t.duration)
                cachedFraction(file.spans, (file.length * (start / fileSec)).toLong(), (file.length * (end / fileSec)).toLong())
            }
            if (fraction >= MIN_FRACTION) tracks += CachedTrack(t.num, t.title, fraction)
        }
    }
    if (tracks.isEmpty()) return null
    return CachedBook(card.slug, card.title, tracks.sortedBy { it.num }, card.tracks.size, bytes)
}

fun cachedTrackLabel(track: CachedTrack): String =
    if (track.whole) "Cached" else "${(track.fraction * 100).toInt().coerceIn(1, 99)}% cached"

/** The line under a cached book: "Whole book · 24 MB", "3 of 12 tracks · 24 MB" or "40% · 24 MB". */
fun cachedBookDetail(book: CachedBook): String {
    val part = when {
        book.whole -> "Whole book"
        book.trackCount == 1 -> cachedTrackLabel(book.tracks.first())
        else -> "${book.tracks.size} of ${book.trackCount} tracks"
    }
    return "$part · ${formatBytes(book.bytes)}"
}

/** The badge on a cover: a download wins over the streaming cache, which may be cleared at any time. */
enum class SavedBadge(val label: String) { DOWNLOADED("Downloaded"), CACHED("Cached"), PARTLY_CACHED("Partly cached") }

fun savedBadge(download: DownloadStatus, cached: CachedBook?): SavedBadge? = when {
    download == DownloadStatus.DOWNLOADED -> SavedBadge.DOWNLOADED
    cached == null -> null
    cached.whole -> SavedBadge.CACHED
    else -> SavedBadge.PARTLY_CACHED
}
