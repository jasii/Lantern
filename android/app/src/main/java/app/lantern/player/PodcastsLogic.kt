package app.lantern.player

/**
 * Plain models and helpers for the Podcasts page, for trying failed downloads again, for refreshing a podcast card and
 * for noticing that a card's audio was swapped. Wording follows the web.
 */

data class PodcastResult(val id: String, val feedUrl: String, val title: String, val author: String, val coverUrl: String?, val episodeCount: Int?)

data class PodcastEpisode(
    val id: String,
    val title: String,
    /** Epoch seconds. */
    val date: Double?,
    /** Seconds. */
    val duration: Double?,
)

data class PodcastFeed(val title: String, val author: String, val coverUrl: String?, val episodes: List<PodcastEpisode>, val more: Boolean)

/** Whether a finished card gets new episodes, how many, and whether that happens without asking. */
data class PodcastFollow(val follows: Boolean, val keep: Int, val autoUpdate: Boolean = false)

const val AUTO_UPDATE_TITLE = "Add new episodes automatically"
const val AUTO_UPDATE_HINT = "New episodes replace the oldest."

/** A file a source job could not get. */
data class FailedFile(val title: String, val message: String)

const val EPISODES_MAX = 50
const val EPISODES_PAGE = 50
const val EPISODE_FILTER_FROM = 20
const val EPISODES_FULL = "At most $EPISODES_MAX episodes on a card."

/** Text that opens a feed straight away, rather than searching. */
fun isFeedAddress(text: String): Boolean {
    val t = text.trim()
    return t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)
}

fun episodeCountText(n: Int?): String = if (n != null && n > 0) countText(n, "episode") else ""

/** Ticks or unticks one; a full pick takes no more. */
fun toggleEpisode(picked: List<String>, id: String): List<String> = when {
    id in picked -> picked - id
    picked.size >= EPISODES_MAX -> picked
    else -> picked + id
}

/** The newest [n]; the list arrives newest first. */
fun newestEpisodes(episodes: List<PodcastEpisode>, n: Int): List<String> = episodes.take(minOf(n, EPISODES_MAX)).map { it.id }

fun filterEpisodes(episodes: List<PodcastEpisode>, query: String): List<PodcastEpisode> {
    val q = query.trim()
    return if (q.isEmpty()) episodes else episodes.filter { it.title.contains(q, ignoreCase = true) }
}

/** "3 episodes, 1 h 12 min"; the length is left out when any of them does not say. */
fun pickedSummary(episodes: List<PodcastEpisode>, picked: List<String>): String {
    val ids = picked.toSet()
    val chosen = episodes.filter { it.id in ids }
    if (chosen.isEmpty()) return "No episodes picked"
    val count = countText(chosen.size, "episode")
    if (chosen.any { it.duration == null || it.duration <= 0 }) return count
    return "$count, ${trackTimeText(chosen.sumOf { it.duration!! })}"
}

fun podcastProblem(status: Int, detail: String, fallback: String): String = when {
    detail.isNotBlank() -> detail
    status == 0 -> "Couldn't reach the server. Try again."
    else -> fallback
}

// ---- Failed files ----

/** "2 of 8 files didn't download"; [total] is how many the job tried. */
fun failedHeading(failed: Int, total: Int): String = "$failed of ${countText(maxOf(total, failed), "file")} didn't download"

/** The files a finished source job could not get. */
fun jobFailedFiles(job: ImportJob): List<FailedFile> = job.results.firstOrNull()?.failed.orEmpty()

/** How many files a source job set out to get: its steps less the last one, which puts them together. */
fun jobFileCount(job: ImportJob): Int = maxOf(0, job.total - 1)

/** Whether nothing came in and the server can try the lot again. */
fun canRetryAll(job: ImportJob): Boolean = !isRunning(job) && job.kind == "source" && job.results.firstOrNull()?.canRetry == true

fun newEpisodesText(added: Int): String = countText(added, "new episode")

// ---- Refreshing ----

/** Only a card of whole episodes can be refreshed. Tracks added from elsewhere are for the server to refuse. */
fun canFollowPodcast(tracks: List<EditTrack>, splitAll: Boolean): Boolean {
    val all = splitAll && anyChapters(tracks)
    return tracks.none { wouldCut(it, all) }
}

// ---- A card whose audio was swapped ----

/** The cards whose card file is not the size it was: their audio under the same addresses is different now. */
fun swappedCards(known: Map<String, Long>, sizes: Map<String, Long>): List<String> =
    sizes.filter { (slug, size) -> size > 0 && known[slug].let { it != null && it != size } }.keys.toList()

/** The cards whose track order changed since it was last seen, as `TracksChangedAt` (0 for never). */
fun reorderedCards(known: Map<String, Double>, now: Map<String, Double>): List<String> =
    now.filter { (slug, at) -> known[slug].let { it != null && it != at } }.keys.toList()

/** Whether a cache entry is audio of [slug] (`…/api/audio/<slug>/<n>`). */
fun isCardAudioKey(key: String, slug: String): Boolean = key.substringAfter("/api/audio/", "").startsWith("$slug/")

/** A copy on the phone that is not the file the server now has. Unknown sizes say nothing. */
fun isStaleCopy(cachedLength: Long, serverBytes: Long): Boolean = cachedLength > 0 && serverBytes > 0 && cachedLength != serverBytes
