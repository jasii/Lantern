package app.lantern.player

/** What the server says about the YouTube helper. Unknown values are null. */
data class YoutubeStatus(
    /** The server has a helper set up. */
    val configured: Boolean,
    /** The helper answered. */
    val available: Boolean,
    val version: String? = null,
    val latest: String? = null,
    val checkedAt: Double? = null,
    val autoUpdate: Boolean = false,
    val previous: String? = null,
    /** "update" or "rollback" while one runs. */
    val busy: String? = null,
    val problem: String? = null,
)

data class YoutubeVideo(
    val id: String,
    val title: String,
    val duration: Double? = null,
    val available: Boolean = true,
    /** Why it cannot be picked. */
    val reason: String = "",
)

data class YoutubeList(
    val title: String,
    val author: String,
    /** A path on our own server. */
    val coverUrl: String?,
    val videos: List<YoutubeVideo>,
    val more: Boolean,
)

/** A list this long or shorter starts with everything ticked. */
const val VIDEOS_ALL_TICKED = 50
const val YTDLP_URL = "https://github.com/yt-dlp/yt-dlp"
const val NO_YOUTUBE_LINK = "No YouTube link in that."

private const val SHARED_TEXT_MAX = 20_000
private const val LINK_MAX = 2_000
private val YOUTUBE_HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")
private val WEB_LINK = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

/**
 * The first YouTube link in [text], which is untrusted. The host must be exactly one of YouTube's, with no name,
 * password or port in front of or after it. Everything else in the text is ignored.
 */
fun youtubeLinkIn(text: String?): String? = WEB_LINK.findAll(text.orEmpty().take(SHARED_TEXT_MAX))
    .map { it.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}') }
    .firstOrNull { link ->
        val host = link.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }
        // A backslash counts as a slash to some readers, so a link with one is not trusted.
        link.length <= LINK_MAX && '\\' !in link && host.lowercase(java.util.Locale.ROOT) in YOUTUBE_HOSTS
    }

fun allVideoPicks(videos: List<YoutubeVideo>): List<String> = videos.filter { it.available }.map { it.id }.distinct()

fun initialVideoPicks(videos: List<YoutubeVideo>): List<String> =
    if (videos.size <= VIDEOS_ALL_TICKED) allVideoPicks(videos) else emptyList()

fun toggleVideo(picked: List<String>, id: String): List<String> = if (id in picked) picked - id else picked + id

fun filterVideos(videos: List<YoutubeVideo>, filter: String): List<YoutubeVideo> {
    val words = filter.trim()
    return if (words.isEmpty()) videos else videos.filter { it.title.contains(words, ignoreCase = true) }
}

/** "12 videos, 48 min"; the length is left out when any is unknown. */
fun videosSummary(videos: List<YoutubeVideo>, picked: List<String>): String {
    val ids = picked.toSet()
    val chosen = videos.filter { it.id in ids }.distinctBy { it.id }
    if (chosen.isEmpty()) return "No videos picked"
    val count = countText(chosen.size, "video")
    if (chosen.any { it.duration == null || it.duration <= 0 }) return count
    return "$count, ${trackTimeText(chosen.sumOf { it.duration!! })}"
}

/** The hint on the System row. */
fun youtubeHint(status: YoutubeStatus): String = when {
    !status.available -> "Not running"
    status.version.isNullOrEmpty() -> "YouTube audio"
    else -> "YouTube audio, version ${status.version}"
}

/** Why a shared link is not opened, or null when it may be. */
fun shareRefusal(serverAdmin: Boolean, configured: Boolean): String? = when {
    !serverAdmin -> "Only the server admin can add from YouTube."
    !configured -> "YouTube isn't set up on this server."
    else -> null
}
